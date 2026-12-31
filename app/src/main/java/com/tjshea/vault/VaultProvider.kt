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
import com.tjshea.vault.core.Box
import com.tjshea.vault.core.ContentReader
import com.tjshea.vault.core.Entry
import com.tjshea.vault.core.Vault
import com.tjshea.vault.core.isInside
import java.io.FileNotFoundException

/**
 * Lets other apps reach the vault like a storage place, only while it is unlocked:
 *  - Vault opens a movie or a document in a player or viewer through this (seekable, unscrambled on the fly,
 *    nothing is ever written out unscrambled);
 *  - the system file picker and the Files app show a "Vault" place while it is unlocked, so files can be
 *    saved into it or opened from it in any app. When locked it disappears.
 *    A file opened to be edited can be saved back, also after Vault was locked (Edits);
 * Document ids are "d:" + the path inside the vault, or, for a file Vault itself opens in another app, "o:" + a code
 * that says nothing about the file ([addressFor]). Encrypted folders are never shown or reached by the first kind, open or
 * not: Android's own Files app writes the names of the folders it showed to a database of its own.
 */
class VaultProvider : DocumentsProvider() {
    companion object {
        const val AUTHORITY = "com.tjshea.vault.documents"
        private const val ROOT = "vault"
        private const val PREFIX = "d:"
        private val reading: MutableSet<ReadCallback> = java.util.concurrent.ConcurrentHashMap.newKeySet()
        /** Players and viewers reading the open vault right now; the app does not lock while they read. */
        fun openReads(): Int { val v = VaultApp.app.vault; return reading.count { it.v === v && it.r.usable } }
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

        /** Ids of files Vault handed to another app itself: "o:" and a code that says nothing about the file. */
        private const val OPENED = "o:"
        /** The files handed out since the vault was opened, by that id. Empty while Vault is locked. */
        private val opened = java.util.concurrent.ConcurrentHashMap<String, Given>()
        /** Which file was handed out (never another one that has its name now), the encrypted folder it is in, and whether the other app may change it. */
        private class Given(val file: Vault.Origin, val edit: Boolean)

        private fun codeOf(id: String) = id.removePrefix(OPENED).substringBefore('.')

        /**
         * The address another app gets to open [e]. It holds no folder and no name (players and Android itself keep
         * the addresses they were given), only a code made with the vault's key and the ending, so apps still see what
         * kind of file it is. The same file gets the same code each time, so a player can go on where Tj stopped. [edit]: the
         * app may change it and save it back.
         */
        fun addressFor(v: Vault, e: Entry, edit: Boolean = false): Uri {
            val code = Edits.saves.codeFor(v, e)
            val ext = Files.knownExt(e.name)
            val id = OPENED + code + if (ext.isEmpty()) "" else ".$ext"
            // One that was opened to be changed before stays that, also when it is only looked at now: that app may still have it.
            opened[id] = Given(Vault.Origin(e.blob ?: "", e.path, e.size, e.modified, e.box), edit || opened[id]?.edit == true || Edits.saves.has(code))
            if (edit) Edits.expect(v, code, e)
            return DocumentsContract.buildDocumentUri(AUTHORITY, id)
        }

        /**
         * Ends what [addressFor] gave out (or only that of the folder [box]): at once here; the caller then takes the permissions
         * back with the result. Not those of files that may be changed: such an app can read nothing while Vault is locked, but it must still
         * be able to save, or what was typed is lost.
         */
        fun closeOpened(box: Box? = null): List<Uri> {
            val ids = opened.filter { box == null || it.value.file.box === box }
            for (i in ids.keys) opened.remove(i)
            return ids.filter { !it.value.edit }.map { DocumentsContract.buildDocumentUri(AUTHORITY, it.key) }
        }

        /**
         * What another app is told a handed-out file is called ("Video 3f9a.mp4"): it may keep that name in its history.
         * The four characters come from the file's code [id], so an app that remembers a page by the name does not
         * mix two files up.
         */
        private fun plainName(name: String, id: String): String {
            val what = when (Files.kind(name)) {
                Kind.IMAGE -> "Picture"
                Kind.VIDEO -> "Video"
                Kind.AUDIO -> "Music"
                Kind.DOC -> "Document"
                Kind.ARCHIVE -> "Archive"
                else -> "File"
            }
            val ext = Files.knownExt(name)
            return "$what ${id.removePrefix(OPENED).take(4)}" + if (ext.isEmpty()) "" else ".$ext"
        }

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

        /** Vault locked: the system's Files app reads every vault folder it still shows again, and finds it closed. */
        fun notifyLocked(c: Context) {
            c.contentResolver.notifyChange(Uri.parse("content://$AUTHORITY/document"), null)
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

    /** The file or folder [id] stands for, to look at or read (null: the vault itself). */
    private fun entryOf(v: Vault, id: String): Entry? {
        if (id.startsWith(OPENED)) {
            // A file that may be changed is known by its note, wherever it was moved and after each save; also once Vault was locked and opened again.
            val o = Edits.saves.origin(v, codeOf(id))
            val e = if (o != null) v.find(o)?.takeIf { it.box === o.box } else opened[id]?.let { g -> v.find(g.file)?.takeIf { it.box === g.file.box } }
            return e ?: throw FileNotFoundException("Not open any more")
        }
        val p = plainPath(v, id)
        if (p.isEmpty()) return null
        return v.entry(p) ?: throw FileNotFoundException("Not in the vault")
    }

    /** The path in [id]; one that is, or is in, an encrypted folder is not there for other apps. */
    private fun plainPath(v: Vault, id: String): String {
        val p = pathOf(id)
        if (p.isNotEmpty() && v.boxes.over(p) != null) throw FileNotFoundException("Not in the vault")
        return p
    }

    /** True for a folder with an encrypted one in it: other apps can't delete or rename it. */
    private fun holdsBox(v: Vault, path: String) = v.boxes.under(path).isNotEmpty()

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
        if (id.startsWith(OPENED)) {
            row.add(Document.COLUMN_DOCUMENT_ID, id)
            row.add(Document.COLUMN_DISPLAY_NAME, plainName(e.name, id))
            row.add(Document.COLUMN_MIME_TYPE, Files.mime(e.name))
            row.add(Document.COLUMN_SIZE, e.size)
            row.add(Document.COLUMN_LAST_MODIFIED, e.modified)
            row.add(Document.COLUMN_FLAGS, if (mayChange(id)) Document.FLAG_SUPPORTS_WRITE else 0)
            return
        }
        row.add(Document.COLUMN_DOCUMENT_ID, idOf(e.path))
        row.add(Document.COLUMN_DISPLAY_NAME, e.name)
        row.add(Document.COLUMN_LAST_MODIFIED, e.modified)
        if (e.isDir) {
            row.add(Document.COLUMN_MIME_TYPE, Document.MIME_TYPE_DIR)
            row.add(Document.COLUMN_FLAGS, Document.FLAG_DIR_SUPPORTS_CREATE or if (VaultApp.app.vault?.let { holdsBox(it, e.path) } == true) 0 else Document.FLAG_SUPPORTS_DELETE or Document.FLAG_SUPPORTS_RENAME)
        } else {
            row.add(Document.COLUMN_MIME_TYPE, Files.mime(e.name))
            row.add(Document.COLUMN_SIZE, e.size)
            var f = Document.FLAG_SUPPORTS_WRITE or Document.FLAG_SUPPORTS_DELETE or Document.FLAG_SUPPORTS_RENAME
            if (Thumbs.canHave(e)) f = f or Document.FLAG_SUPPORTS_THUMBNAIL
            row.add(Document.COLUMN_FLAGS, f)
        }
    }

    /** True for a file that Vault opened in another app to be changed there. */
    private fun mayChange(id: String) = id.startsWith(OPENED) && (Edits.saves.has(codeOf(id)) || opened[id]?.edit == true)

    /** Waits until what another app has just saved to [id] is stored: it reads the file, or asks for its size, right after that. */
    private fun settle(id: String, content: Boolean = false) {
        if (!Edits.busy() && Edits.saves.nothingWaits()) return
        val code = codeFor(id) ?: return
        Edits.settle(code)
        Edits.before(code, content)
    }

    /** The entry of [id], or null when it is a file that may be changed and Vault (or its encrypted folder) is locked: then it can still be saved. */
    private fun entryIfOpen(id: String): Entry? = try { entryOf(vault(), id) } catch (x: FileNotFoundException) { if (mayChange(id)) null else throw x }

    /** The code of the address of the file [id]; null for what is none, or when it is not known now. */
    private fun codeFor(id: String): String? = if (id.startsWith(OPENED)) codeOf(id) else VaultApp.app.vault?.let { v -> runCatching { entryOf(v, id)?.takeIf { !it.isDir }?.let { Edits.saves.codeFor(v, it) } }.getOrNull() }

    override fun queryDocument(documentId: String, projection: Array<out String>?): Cursor {
        settle(documentId)
        val c = MatrixCursor(projection ?: DOC_COLS)
        val e = if (mayChange(documentId)) entryIfOpen(documentId) else entryOf(vault(), documentId)
        if (e != null || !documentId.startsWith(OPENED)) { addRow(c, documentId, e); return c }
        // Locked. An app that is about to save asks what it may do; it learns nothing it was not told before.
        val saved = Edits.saves.waiting(codeOf(documentId))
        c.newRow().apply {
            add(Document.COLUMN_DOCUMENT_ID, documentId)
            add(Document.COLUMN_DISPLAY_NAME, plainName(documentId, documentId))
            add(Document.COLUMN_MIME_TYPE, Files.mime(documentId))
            if (saved != null) { add(Document.COLUMN_SIZE, saved.size); add(Document.COLUMN_LAST_MODIFIED, saved.time) }
            add(Document.COLUMN_FLAGS, Document.FLAG_SUPPORTS_WRITE)
        }
        return c
    }

    override fun queryChildDocuments(parentDocumentId: String, projection: Array<out String>?, sortOrder: String?): Cursor {
        val v = vault()
        val dir = plainPath(v, parentDocumentId)
        val c = MatrixCursor(projection ?: DOC_COLS)
        for (e in Files.sorted(v.children(dir).filter { it.box == null }, Settings.SORT_NAME)) addRow(c, idOf(e.path), e)
        c.setNotificationUri(context!!.contentResolver, DocumentsContract.buildChildDocumentsUri(AUTHORITY, parentDocumentId))
        return c
    }

    override fun querySearchDocuments(rootId: String, query: String, projection: Array<out String>?): Cursor {
        val v = vault()
        val c = MatrixCursor(projection ?: DOC_COLS)
        for (e in v.search(query, 300, boxed = false)) addRow(c, idOf(e.path), e)
        return c
    }

    override fun isChildDocument(parentDocumentId: String, documentId: String): Boolean =
        runCatching { isInside(pathOf(documentId), pathOf(parentDocumentId)) }.getOrDefault(false)

    override fun getDocumentType(documentId: String): String {
        if (mayChange(documentId)) return Files.mime(documentId)
        val e = entryOf(vault(), documentId) ?: return Document.MIME_TYPE_DIR
        return if (e.isDir) Document.MIME_TYPE_DIR else Files.mime(e.name)
    }

    override fun openDocument(documentId: String, mode: String, signal: CancellationSignal?): ParcelFileDescriptor {
        // Every mode but these gives the app what is in the file.
        settle(documentId, content = mode != "w" && 't' !in mode)
        val change = mayChange(documentId)
        if (mode != "r" && documentId.startsWith(OPENED)) {
            if (!change) throw FileNotFoundException("This file was opened only to be read")
            val e = entryIfOpen(documentId)
            return Edits.open(codeOf(documentId), mode, VaultApp.app.vault.takeIf { e != null }, e)
        }
        val v = vault()
        val e = entryOf(v, documentId) ?: throw FileNotFoundException("A folder")
        if (e.isDir) throw FileNotFoundException("A folder")
        // A new file, and a very big one, is stored as it comes in; any other goes in as a whole once the other app is done.
        if ((mode == "w" || mode == "wt") && (e.size == 0L || e.size > Edits.LIMIT)) return openForWrite(v, e)
        if (mode != "r") return Edits.open(Edits.saves.codeFor(v, e), mode, v, e)
        if (Edits.busy()) Edits.reading(Edits.saves.codeFor(v, e), e)?.let { return it }
        val sm = context!!.getSystemService(StorageManager::class.java)
        // Android serves the file through a small FUSE mount that it sometimes fails to bring back up ("mount point is
        // unavailable"): a few tries, each with a fresh reader, before giving up.
        var last: Throwable? = null
        for (attempt in 0 until 4) {
            if (attempt > 0) Thread.sleep(150L * attempt)
            // Saved by another app in this very moment, the stored file of [e] is gone: then it is the new one that is read.
            val reader = try { v.reader(if (attempt == 0) e else entryOf(v, documentId)!!) } catch (x: java.io.IOException) { last = x; continue }
            val back = ReadCallback(v, reader)
            reading.add(back)
            try {
                return sm.openProxyFileDescriptor(ParcelFileDescriptor.MODE_READ_ONLY, back, proxyHandler)
            } catch (t: Throwable) {
                last = t
                reading.remove(back)
                runCatching { reader.close() }
                android.util.Log.w("Vault", "proxy open failed (try ${attempt + 1})", t)
            }
        }
        throw FileNotFoundException("Could not open the file: ${last?.message}")
    }

    /** Serves an open file to another app; once the vault locks, it reads nothing more. */
    private class ReadCallback(val v: Vault, val r: ContentReader) : ProxyFileDescriptorCallback() {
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
            reading.remove(this)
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
        val dir = plainPath(v, parentDocumentId)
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
        val p = plainPath(v, documentId)
        if (p.isEmpty()) throw UnsupportedOperationException("The vault itself cannot be deleted")
        if (holdsBox(v, p)) throw FileNotFoundException("It holds an encrypted folder")
        v.delete(listOf(p))
    }

    override fun renameDocument(documentId: String, displayName: String): String {
        val v = vault()
        val p = plainPath(v, documentId)
        if (p.isEmpty()) throw UnsupportedOperationException()
        if (holdsBox(v, p)) throw FileNotFoundException("It holds an encrypted folder")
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
