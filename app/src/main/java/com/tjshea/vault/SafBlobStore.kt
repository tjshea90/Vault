package com.tjshea.vault

import android.content.ContentResolver
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.system.Os
import com.tjshea.vault.core.BlobInfo
import com.tjshea.vault.core.BlobOutput
import com.tjshea.vault.core.BlobStore
import com.tjshea.vault.core.InboxItem
import com.tjshea.vault.core.KeyFile
import com.tjshea.vault.core.RandomFile
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.IOException

/**
 * The vault folder Tj picked, reached through the Storage Access Framework. Every read and write goes
 * through a real file descriptor (pread/pwrite), so after the open it runs at the speed of the disk.
 * Layout (from 1.0.4): the key file and .nomedia in the folder, the stored files in its hidden
 * [BlobStore.DATA_DIR] (with its own .nomedia), so a file manager shows the folder as empty. Files
 * 1.0.3 kept in the folder itself are still found, and are moved in the background (Vault.tidy).
 */
class SafBlobStore(private val cr: ContentResolver, private val tree: Uri) : BlobStore {
    private val treeDocId: String = DocumentsContract.getTreeDocumentId(tree)
    private val dirUri: Uri = DocumentsContract.buildDocumentUriUsingTree(tree, treeDocId)
    private val ids = HashMap<String, String>()
    /** The hidden data folder's id, once found or made; null while unknown (then files go in the folder itself). */
    @Volatile private var dataId: String? = null

    private class Child(val id: String, val name: String, val isDir: Boolean, val size: Long, val modified: Long)

    override val label: String
        get() = treeDocId.substringAfter(':').ifEmpty { treeDocId }.substringAfterLast('/').ifEmpty { "Vault folder" }

    /** True when the folder is still there and still ours to use. */
    fun reachable(): Boolean = runCatching {
        cr.query(dirUri, arrayOf(Document.COLUMN_DOCUMENT_ID), null, null, null)?.use { it.moveToFirst() } ?: false
    }.getOrDefault(false)

    private fun docUri(id: String): Uri = DocumentsContract.buildDocumentUriUsingTree(tree, id)

    private fun uriOf(name: String): Uri {
        val id = synchronized(ids) { ids[name] } ?: "${dataId ?: treeDocId}/$name"
        return docUri(id)
    }

    private fun children(parentId: String): List<Child> {
        val kids = DocumentsContract.buildChildDocumentsUriUsingTree(tree, parentId)
        val cols = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED, Document.COLUMN_MIME_TYPE)
        val out = ArrayList<Child>()
        val c = cr.query(kids, cols, null, null, null) ?: throw IOException("The vault folder cannot be read")
        c.use {
            // Columns by name: a provider may return them in another order than asked for.
            val iId = it.getColumnIndex(Document.COLUMN_DOCUMENT_ID)
            val iName = it.getColumnIndex(Document.COLUMN_DISPLAY_NAME)
            val iSize = it.getColumnIndex(Document.COLUMN_SIZE)
            val iMod = it.getColumnIndex(Document.COLUMN_LAST_MODIFIED)
            val iMime = it.getColumnIndex(Document.COLUMN_MIME_TYPE)
            if (iId < 0 || iName < 0 || iMime < 0) throw IOException("The vault folder cannot be read")
            while (it.moveToNext()) {
                val id = it.getString(iId) ?: continue
                val name = it.getString(iName) ?: continue
                out.add(Child(id, name, it.getString(iMime) == Document.MIME_TYPE_DIR,
                    if (iSize < 0 || it.isNull(iSize)) 0L else it.getLong(iSize), if (iMod < 0 || it.isNull(iMod)) 0L else it.getLong(iMod)))
            }
        }
        return out
    }

    /** Files in the folder itself; remembers their ids (the data folder's too). */
    private fun rootFiles(): List<Child> {
        val all = children(treeDocId)
        all.firstOrNull { it.isDir && it.name == BlobStore.DATA_DIR }?.let { dataId = it.id }
        val files = all.filter { !it.isDir }
        synchronized(ids) { for (f in files) ids[f.name] = f.id }
        return files
    }

    private fun dataFiles(): List<Child> {
        val d = dataId ?: return emptyList()
        val files = children(d).filter { !it.isDir }
        synchronized(ids) { for (f in files) ids[f.name] = f.id }
        return files
    }

    override fun prepare() {
        val root = rootFiles()
        if (root.none { it.name == KeyFile.NOMEDIA }) makeEmpty(dirUri, KeyFile.NOMEDIA)
        if (dataId == null) dataId = makeDataDir()
        val d = dataId ?: return
        if (children(d).none { it.name == KeyFile.NOMEDIA }) makeEmpty(docUri(d), KeyFile.NOMEDIA)
    }

    private fun makeEmpty(parent: Uri, name: String) {
        runCatching {
            val u = DocumentsContract.createDocument(cr, parent, "application/octet-stream", name) ?: return
            if (DocumentsContract.getDocumentId(u).substringAfterLast('/') != name) DocumentsContract.deleteDocument(cr, u)
        }
    }

    /** Makes the hidden data folder; null (the folder itself is used, as in 1.0.3) when the storage will not. */
    private fun makeDataDir(): String? = runCatching {
        val u = DocumentsContract.createDocument(cr, dirUri, Document.MIME_TYPE_DIR, BlobStore.DATA_DIR) ?: return null
        val id = DocumentsContract.getDocumentId(u)
        if (id.substringAfterLast('/') != BlobStore.DATA_DIR) {
            runCatching { DocumentsContract.deleteDocument(cr, u) }
            return null
        }
        id
    }.getOrNull()

    /** Stored files: everything not hidden in the data folder; in the folder itself, only stored names (1.0.3). */
    override fun list(): List<BlobInfo> {
        val root = rootFiles().filter { storedInRoot(it) }
        return (dataFiles().filter { !it.name.startsWith(".") } + root).map { BlobInfo(it.name, it.size, it.modified) }
    }

    override fun legacy(): List<String> {
        if (dataId == null) return emptyList()
        return rootFiles().filter { storedInRoot(it) }.map { it.name }
    }

    /** A stored file left in the folder itself (1.0.3): a stored name AND a vault file's start or end (else it is Tj's). */
    private fun storedInRoot(c: Child): Boolean = !c.isDir && BlobStore.isStoredName(c.name) && runCatching {
        cr.openFileDescriptor(docUri(c.id), "r")!!.use { pfd ->
            val fd = pfd.fileDescriptor
            val n = android.system.Os.fstat(fd).st_size
            if (n < 8) return@use false
            val head = ByteArray(8); val tail = ByteArray(8)
            android.system.Os.pread(fd, head, 0, 8, 0); android.system.Os.pread(fd, tail, 0, 8, n - 8)
            head.contentEquals("TJVBLOB1".toByteArray()) || tail.contentEquals("TJVFOOT3".toByteArray())
        }
    }.getOrDefault(true)

    @Volatile private var rootNames: Set<String> = emptySet()

    override fun named(prefix: String): List<BlobInfo> {
        // Only "<prefix><stored id>": a file of Tj's named like ".j-notes" is never a working file of the vault.
        val root = rootFiles().filter { BlobStore.isWorkingName(it.name, prefix) }
        rootNames = root.map { it.name }.toSet()
        return (dataFiles().filter { BlobStore.isWorkingName(it.name, prefix) } + root).map { BlobInfo(it.name, it.size, it.modified) }
    }

    override fun inRoot(name: String): Boolean = name in rootNames && dataFiles().none { it.name == name }

    override fun relocate(name: String): Boolean {
        val d = dataId ?: return false
        val moved = runCatching { DocumentsContract.moveDocument(cr, uriOf(name), dirUri, docUri(d)) }.getOrNull() ?: return false
        val id = DocumentsContract.getDocumentId(moved)
        synchronized(ids) { ids[name] = id }
        if (id.substringAfterLast('/') != name) {
            // The storage gave it another name: put it back as it was.
            runCatching { DocumentsContract.moveDocument(cr, moved, docUri(d), dirUri) }?.getOrNull()?.let {
                synchronized(ids) { ids[name] = DocumentsContract.getDocumentId(it) }
            }
            return false
        }
        return true
    }

    /** Unfinished copies: in the data folder, or in the folder itself where the storage would not make one. */
    override fun temps(): List<BlobInfo> = named(BlobStore.TEMP_PREFIX)

    // ------------------------------------------------------------ the inbox (what Tj put in the folder itself)

    /** Inbox path ("Trip/a.jpg") to document id, from the last [inbox]. */
    private val inboxIds = HashMap<String, String>()

    override fun inbox(): List<InboxItem> {
        val out = ArrayList<InboxItem>()
        val found = HashMap<String, String>()
        fun walk(parentId: String, rel: String) {
            for (c in children(parentId).sortedBy { it.name }) {
                if (c.isDir && holdsVault(c.id)) continue // another vault (or a copy of this one) is never taken in
                val r = "$rel/${c.name}"
                found[r] = c.id
                out.add(InboxItem(r, c.isDir, if (c.isDir) 0 else c.size, c.modified))
                if (c.isDir) walk(c.id, r)
            }
        }
        for (c in children(treeDocId).sortedBy { it.name }) {
            if (c.name.startsWith(".")) continue // the key file, .nomedia, the data folder, working files
            if (!c.isDir && storedInRoot(c)) continue
            // Never another vault, never the Android folder of a storage root.
            if (c.isDir && (holdsVault(c.id) || (c.name.equals("Android", true) && children(c.id).any { it.isDir && (it.name == "data" || it.name == "obb") }))) continue
            found[c.name] = c.id
            out.add(InboxItem(c.name, c.isDir, if (c.isDir) 0 else c.size, c.modified))
            if (c.isDir) walk(c.id, c.name)
        }
        synchronized(inboxIds) { inboxIds.clear(); inboxIds.putAll(found) }
        return out
    }

    private fun holdsVault(dirId: String): Boolean = children(dirId).any { !it.isDir && it.name == KeyFile.NAME }

    private fun inboxUri(rel: String): Uri = docUri(synchronized(inboxIds) { inboxIds[rel] } ?: throw IOException("$rel is gone"))

    // Through the Storage Access Framework, files are not renamed in (a move cut off half-way could not be found
    // again): they are copied, checked, and then deleted (Vault.takeInbox). With direct access they are renamed.
    override fun openInbox(rel: String): java.io.InputStream =
        cr.openInputStream(inboxUri(rel)) ?: throw IOException("$rel cannot be read")

    override fun deleteInbox(rel: String): Boolean =
        runCatching { DocumentsContract.deleteDocument(cr, inboxUri(rel)) }.getOrDefault(false)

    override fun removeInboxDir(rel: String): Boolean = runCatching {
        val id = synchronized(inboxIds) { inboxIds[rel] } ?: return false
        if (children(id).isNotEmpty()) return false
        DocumentsContract.deleteDocument(cr, docUri(id))
    }.getOrDefault(false)

    override fun create(name: String): BlobOutput {
        val parent = dataId?.let { docUri(it) } ?: dirUri
        val uri = DocumentsContract.createDocument(cr, parent, "application/octet-stream", name)
            ?: throw IOException("The vault folder refused a new file (is it full or gone?)")
        val made = DocumentsContract.getDocumentId(uri)
        if (made.substringAfterLast('/') != name) {
            runCatching { DocumentsContract.deleteDocument(cr, uri) }
            throw IOException("The vault folder renamed a new file")
        }
        synchronized(ids) { ids[name] = made }
        val pfd = cr.openFileDescriptor(uri, "w") ?: throw IOException("Cannot write $name")
        val out = FileOutputStream(pfd.fileDescriptor)
        return object : BlobOutput() {
            override fun write(b: Int) = out.write(b)
            override fun write(b: ByteArray, off: Int, len: Int) = out.write(b, off, len)
            override fun flush() = out.flush()
            override fun sync() { out.flush(); pfd.fileDescriptor.sync() }
            override fun close() { runCatching { out.close() }; pfd.close() }
        }
    }

    override fun rename(from: String, to: String): Boolean {
        val u = runCatching { DocumentsContract.renameDocument(cr, uriOf(from), to) }.getOrNull() ?: return false
        val id = DocumentsContract.getDocumentId(u)
        synchronized(ids) { ids.remove(from); ids[if (id.substringAfterLast('/') == to) to else id.substringAfterLast('/')] = id }
        if (id.substringAfterLast('/') != to) {
            // Renamed to something else (a clash the storage resolved itself): put the old name back.
            runCatching { DocumentsContract.renameDocument(cr, u, from) }.getOrNull()?.let { back ->
                synchronized(ids) { ids[from] = DocumentsContract.getDocumentId(back) }
            }
            return false
        }
        return true
    }

    override fun openRead(name: String): RandomFile = open(name, "r")
    override fun openReadWrite(name: String): RandomFile = open(name, "rw")

    private fun open(name: String, mode: String): RandomFile {
        val pfd = try {
            cr.openFileDescriptor(uriOf(name), mode)
        } catch (e: FileNotFoundException) {
            null
        } ?: throw IOException("$name is missing")
        return PfdFile(pfd)
    }

    override fun delete(name: String): Boolean {
        val ok = runCatching { DocumentsContract.deleteDocument(cr, uriOf(name)) }.getOrDefault(false)
        if (ok) synchronized(ids) { ids.remove(name) }
        return ok
    }

    private fun keyUri(): Uri? {
        val id = synchronized(ids) { ids[KeyFile.NAME] }
            ?: runCatching { rootFiles() }.getOrNull()?.firstOrNull { it.name == KeyFile.NAME }?.id
            ?: return null
        return docUri(id)
    }

    override fun readKeyFile(): ByteArray? = runCatching {
        val u = keyUri() ?: return null
        cr.openInputStream(u)?.use { it.readBytes() }
    }.getOrNull()

    override fun writeKeyFile(bytes: ByteArray) {
        val u = keyUri() ?: run {
            val made = DocumentsContract.createDocument(cr, dirUri, "application/octet-stream", KeyFile.NAME)
                ?: throw IOException("The vault folder refused the key file")
            val id = DocumentsContract.getDocumentId(made)
            if (id.substringAfterLast('/') != KeyFile.NAME) {
                runCatching { DocumentsContract.deleteDocument(cr, made) }
                throw IOException("The vault folder renamed the key file")
            }
            synchronized(ids) { ids[KeyFile.NAME] = id }
            made
        }
        cr.openFileDescriptor(u, "wt")!!.use { pfd ->
            FileOutputStream(pfd.fileDescriptor).use { it.write(bytes); it.flush(); pfd.fileDescriptor.sync() }
        }
        runCatching { prepare() }
    }

    override fun freeSpace(): Long = runCatching {
        cr.openFileDescriptor(keyUri()!!, "r")!!.use { pfd ->
            val s = Os.fstatvfs(pfd.fileDescriptor)
            s.f_bavail * s.f_bsize
        }
    }.getOrDefault(-1L)

    private class PfdFile(private val pfd: ParcelFileDescriptor) : RandomFile {
        private val fd = pfd.fileDescriptor
        override val length: Long get() = Os.fstat(fd).st_size
        override fun read(pos: Long, buf: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            val n = Os.pread(fd, buf, off, len, pos)
            return if (n == 0) -1 else n
        }
        override fun write(pos: Long, buf: ByteArray, off: Int, len: Int) {
            var done = 0
            while (done < len) done += Os.pwrite(fd, buf, off + done, len - done, pos + done)
        }
        override fun sync() = fd.sync()
        override fun truncate(size: Long) = Os.ftruncate(fd, size)
        override fun close() = pfd.close()
    }
}
