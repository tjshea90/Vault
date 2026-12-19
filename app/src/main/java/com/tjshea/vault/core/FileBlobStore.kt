package com.tjshea.vault.core

import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer

/**
 * A vault folder reached with plain file paths: on the tablet when Vault may use its storage directly (1.1.0+,
 * much faster than the Storage Access Framework, and it lets files be moved in by renaming them), and in tests.
 * Same layout as on the tablet: the key file and [KeyFile.NOMEDIA] in [dir], the stored files in the hidden
 * [BlobStore.DATA_DIR] under it; files stored by 1.0.3 in [dir] itself are still found. Anything else in [dir]
 * is what Tj put there with a file manager ([inbox]), to be hidden.
 */
class FileBlobStore(val dir: File) : BlobStore {
    private val data = File(dir, BlobStore.DATA_DIR)

    init {
        dir.mkdirs()
    }

    override val label: String get() = dir.name

    override fun prepare() {
        data.mkdirs()
        for (d in listOf(dir, data)) File(d, KeyFile.NOMEDIA).let { if (!it.exists()) runCatching { it.writeBytes(ByteArray(0)) } }
    }

    private fun files(d: File): List<File> = d.listFiles().orEmpty().filter { it.isFile }

    private fun info(f: File) = BlobInfo(f.name, f.length(), f.lastModified())

    /** Stored files: everything not hidden in the data folder; in the folder itself, only stored names (1.0.3). */
    override fun list(): List<BlobInfo> =
        (files(data).filter { !it.name.startsWith(".") } + files(dir).filter { storedInRoot(it) }).map { info(it) }

    override fun legacy(): List<String> = files(dir).filter { storedInRoot(it) }.map { it.name }

    /** A stored file left in the folder itself: a stored name AND a vault file's start or end (else it is Tj's). */
    private fun storedInRoot(f: File): Boolean = BlobStore.isStoredName(f.name) && runCatching {
        java.io.RandomAccessFile(f, "r").use { r ->
            val head = ByteArray(8); val tail = ByteArray(8)
            r.length() >= 8 && run { r.seek(0); r.readFully(head); r.seek(r.length() - 8); r.readFully(tail); true } &&
                (head.contentEquals("TJVBLOB1".toByteArray()) || tail.contentEquals("TJVFOOT3".toByteArray()))
        }
    }.getOrDefault(true)

    override fun relocate(name: String): Boolean {
        data.mkdirs()
        val from = File(dir, name)
        val to = File(data, name)
        return from.isFile && !to.exists() && from.renameTo(to)
    }

    override fun temps(): List<BlobInfo> = named(BlobStore.TEMP_PREFIX)

    override fun named(prefix: String): List<BlobInfo> =
        (listed(data) + listed(dir)).filter { BlobStore.isWorkingName(it.name, prefix) }.map { info(it) }

    /** The files in [d]; throws when [d] exists but cannot be listed (an I/O error is never read as "no files"). */
    private fun listed(d: File): List<File> =
        (d.listFiles() ?: if (d.exists()) throw IOException("${d.name} cannot be listed") else emptyArray()).filter { it.isFile }

    override fun inRoot(name: String): Boolean = File(dir, name).isFile && !File(data, name).exists()

    /** Where [name] is: the data folder, or the vault folder itself for a 1.0.3 file. */
    private fun fileOf(name: String): File {
        val f = File(data, name)
        if (f.exists()) return f
        val old = File(dir, name)
        return if (old.exists() && !name.startsWith(".")) old else f
    }

    override fun create(name: String): BlobOutput {
        data.mkdirs()
        val f = File(data, name)
        if (f.exists() || File(dir, name).exists()) throw IOException("$name exists")
        val out = FileOutputStream(f)
        return object : BlobOutput() {
            override fun write(b: Int) = out.write(b)
            override fun write(b: ByteArray, off: Int, len: Int) = out.write(b, off, len)
            override fun flush() = out.flush()
            override fun sync() { out.flush(); out.fd.sync() }
            override fun close() = out.close()
        }
    }

    override fun rename(from: String, to: String): Boolean {
        val src = fileOf(from)
        val dst = File(src.parentFile, to)
        return (src.isFile && !dst.exists() && !File(data, to).exists() && src.renameTo(dst)).also { if (it) syncDir(dst.parentFile) }
    }

    /** Makes a rename in [d] reach the disk (before an original elsewhere is deleted). */
    private fun syncDir(d: File?) {
        if (d == null) return
        runCatching { java.nio.channels.FileChannel.open(d.toPath(), java.nio.file.StandardOpenOption.READ).use { it.force(true) } }
    }

    override fun openRead(name: String): RandomFile = open(name, "r")
    override fun openReadWrite(name: String): RandomFile = open(name, "rw")

    private fun open(name: String, mode: String): RandomFile {
        val f = fileOf(name)
        if (!f.isFile) throw IOException("$name is missing")
        return PathFile(RandomAccessFile(f, mode))
    }

    /** Positional reads and writes (safe from several threads at once, as a player and a picture loader read). */
    private class PathFile(private val raf: RandomAccessFile) : RandomFile {
        private val ch = raf.channel
        override val length: Long get() = ch.size()
        override fun read(pos: Long, buf: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            return ch.read(ByteBuffer.wrap(buf, off, len), pos)
        }
        override fun write(pos: Long, buf: ByteArray, off: Int, len: Int) {
            val bb = ByteBuffer.wrap(buf, off, len)
            var p = pos
            while (bb.hasRemaining()) p += ch.write(bb, p)
        }
        override fun sync() = ch.force(true)
        override fun truncate(size: Long) { ch.truncate(size) }
        override fun close() = raf.close()
    }

    override fun delete(name: String): Boolean = fileOf(name).delete()

    override fun readKeyFile(): ByteArray? = File(dir, KeyFile.NAME).takeIf { it.isFile }?.readBytes()

    override fun writeKeyFile(bytes: ByteArray) {
        val tmp = File(dir, KeyFile.NAME + ".new")
        FileOutputStream(tmp).use { it.write(bytes); it.flush(); it.fd.sync() }
        if (!tmp.renameTo(File(dir, KeyFile.NAME))) {
            tmp.delete()
            FileOutputStream(File(dir, KeyFile.NAME)).use { it.write(bytes); it.flush(); it.fd.sync() }
        }
        prepare()
    }

    override fun freeSpace(): Long = dir.usableSpace

    // ------------------------------------------------------------ the inbox (what Tj put in the folder itself)

    override fun inbox(): List<InboxItem> {
        val out = ArrayList<InboxItem>()
        fun walk(d: File, rel: String) {
            for (c in d.listFiles().orEmpty().sortedBy { it.name }) {
                val r = if (rel.isEmpty()) c.name else "$rel/${c.name}"
                if (c.isDirectory) { if (holdsVault(c)) continue; out.add(InboxItem(r, true, 0, c.lastModified())); walk(c, r) }
                else if (c.isFile) out.add(InboxItem(r, false, c.length(), c.lastModified()))
            }
        }
        for (c in dir.listFiles().orEmpty().sortedBy { it.name }) {
            if (c.name.startsWith(".")) continue // the key file, .nomedia, the data folder, working files
            if (c.isDirectory) {
                // Never another vault (or a copy of this one), never the Android folder of a storage root.
                if (holdsVault(c) || (c.name.equals("Android", true) && (File(c, "data").isDirectory || File(c, "obb").isDirectory))) continue
                out.add(InboxItem(c.name, true, 0, c.lastModified())); walk(c, c.name)
            }
            else if (c.isFile && !storedInRoot(c)) out.add(InboxItem(c.name, false, c.length(), c.lastModified()))
        }
        return out
    }

    private fun holdsVault(d: File): Boolean = File(d, KeyFile.NAME).isFile

    private fun inboxFile(rel: String): File {
        if (rel.isEmpty() || rel.split('/').any { it == ".." || it == "." || it.isEmpty() }) throw IOException("Bad name $rel")
        return File(dir, rel)
    }

    override fun adoptInbox(rel: String, name: String, length: Long, modified: Long): Boolean {
        data.mkdirs()
        val src = inboxFile(rel)
        val dst = File(data, name)
        if (!src.isFile || src.length() != length || src.lastModified() != modified || dst.exists()) return false
        return src.renameTo(dst).also { if (it) { syncDir(data); syncDir(src.parentFile) } }
    }

    override fun openInbox(rel: String): InputStream = FileInputStream(inboxFile(rel))

    override fun deleteInbox(rel: String): Boolean = inboxFile(rel).let { it.delete() || !it.exists() }

    override fun removeInboxDir(rel: String): Boolean = inboxFile(rel).let { it.isDirectory && it.list()?.isEmpty() == true && it.delete() }

    override fun moveInFile(path: String, name: String): Boolean {
        data.mkdirs()
        val src = File(path)
        val dst = File(data, name)
        // Never the vault's own files.
        val inside = runCatching { src.canonicalPath.startsWith(dir.canonicalPath + File.separator) }.getOrDefault(true)
        return (!inside && src.isFile && !dst.exists() && src.renameTo(dst)).also { if (it) { syncDir(data); syncDir(src.parentFile) } }
    }

    override fun moveOutFile(name: String, path: String): Boolean {
        val src = File(data, name)
        val dst = File(path)
        return (src.isFile && !dst.exists() && dst.parentFile?.isDirectory == true && src.renameTo(dst))
            .also { if (it) { syncDir(data); syncDir(dst.parentFile) } }
    }

    override fun returnToInbox(name: String, rel: String): Boolean = moveOutFile(name, inboxFile(rel).path)
}
