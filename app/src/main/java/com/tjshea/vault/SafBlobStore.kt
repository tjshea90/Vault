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
import com.tjshea.vault.core.KeyFile
import com.tjshea.vault.core.RandomFile
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.IOException

/**
 * The vault folder Tj picked, reached through the Storage Access Framework. Every read and write goes
 * through a real file descriptor (pread/pwrite), so after the open it runs at the speed of the disk.
 */
class SafBlobStore(private val cr: ContentResolver, private val tree: Uri) : BlobStore {
    private val treeDocId: String = DocumentsContract.getTreeDocumentId(tree)
    private val dirUri: Uri = DocumentsContract.buildDocumentUriUsingTree(tree, treeDocId)
    private val ids = HashMap<String, String>()

    override val label: String
        get() = treeDocId.substringAfter(':').ifEmpty { treeDocId }.substringAfterLast('/').ifEmpty { "Vault folder" }

    /** True when the folder is still there and still ours to use. */
    fun reachable(): Boolean = runCatching {
        cr.query(dirUri, arrayOf(Document.COLUMN_DOCUMENT_ID), null, null, null)?.use { it.moveToFirst() } ?: false
    }.getOrDefault(false)

    private fun uriOf(name: String): Uri {
        val id = synchronized(ids) { ids[name] } ?: "$treeDocId/$name"
        return DocumentsContract.buildDocumentUriUsingTree(tree, id)
    }

    private fun listAll(): List<Triple<String, String, Pair<Long, Long>>> {
        val kids = DocumentsContract.buildChildDocumentsUriUsingTree(tree, treeDocId)
        val cols = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED, Document.COLUMN_MIME_TYPE)
        val out = ArrayList<Triple<String, String, Pair<Long, Long>>>()
        val c = cr.query(kids, cols, null, null, null) ?: throw IOException("The vault folder cannot be read")
        c.use {
            while (it.moveToNext()) {
                if (it.getString(4) == Document.MIME_TYPE_DIR) continue
                val id = it.getString(0) ?: continue
                val name = it.getString(1) ?: continue
                out.add(Triple(id, name, (if (it.isNull(2)) 0L else it.getLong(2)) to (if (it.isNull(3)) 0L else it.getLong(3))))
            }
        }
        synchronized(ids) { for ((id, name) in out) ids[name] = id }
        return out
    }

    override fun list(): List<BlobInfo> =
        listAll().filter { !it.second.startsWith(".") }.map { BlobInfo(it.second, it.third.first, it.third.second) }

    override fun create(name: String): BlobOutput {
        val uri = DocumentsContract.createDocument(cr, dirUri, "application/octet-stream", name)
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

    override fun readKeyFile(): ByteArray? {
        val known = synchronized(ids) { ids.containsKey(KeyFile.NAME) }
        if (!known) runCatching { listAll() }
        return runCatching {
            cr.openInputStream(uriOf(KeyFile.NAME))?.use { it.readBytes() }
        }.getOrNull()
    }

    override fun writeKeyFile(bytes: ByteArray) {
        val all = runCatching { listAll() }.getOrDefault(emptyList()).map { it.second }.toSet()
        if (KeyFile.NAME !in all) {
            val uri = DocumentsContract.createDocument(cr, dirUri, "application/octet-stream", KeyFile.NAME)
                ?: throw IOException("The vault folder refused the key file")
            synchronized(ids) { ids[KeyFile.NAME] = DocumentsContract.getDocumentId(uri) }
        }
        cr.openFileDescriptor(uriOf(KeyFile.NAME), "wt")!!.use { pfd ->
            FileOutputStream(pfd.fileDescriptor).use { it.write(bytes); it.flush(); pfd.fileDescriptor.sync() }
        }
        if (KeyFile.NOMEDIA !in all) {
            runCatching { DocumentsContract.createDocument(cr, dirUri, "application/octet-stream", KeyFile.NOMEDIA) }
        }
    }

    override fun freeSpace(): Long = runCatching {
        cr.openFileDescriptor(uriOf(KeyFile.NAME), "r")!!.use { pfd ->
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
        override fun close() = pfd.close()
    }
}
