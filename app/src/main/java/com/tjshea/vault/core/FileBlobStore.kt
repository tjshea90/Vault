package com.tjshea.vault.core

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile

/**
 * A vault folder reached with plain file paths (tests, and any place the app can read directly).
 * Same layout as on the tablet: the key file and [KeyFile.NOMEDIA] in [dir], the stored files in the
 * hidden [BlobStore.DATA_DIR] under it; files stored by 1.0.3 in [dir] itself are still found.
 */
class FileBlobStore(val dir: File) : BlobStore {
    private val data = File(dir, BlobStore.DATA_DIR)

    init {
        dir.mkdirs()
    }

    override val label: String get() = dir.name

    override fun prepare() {
        data.mkdirs()
        for (d in listOf(dir, data)) File(d, KeyFile.NOMEDIA).let { if (!it.exists()) it.writeBytes(ByteArray(0)) }
    }

    private fun stored(d: File): List<File> = d.listFiles().orEmpty().filter { it.isFile && !it.name.startsWith(".") }

    override fun list(): List<BlobInfo> =
        (stored(data) + stored(dir)).map { BlobInfo(it.name, it.length(), it.lastModified()) }

    override fun legacy(): List<String> = stored(dir).map { it.name }

    override fun relocate(name: String): Boolean {
        data.mkdirs()
        val from = File(dir, name)
        val to = File(data, name)
        return from.isFile && !to.exists() && from.renameTo(to)
    }

    override fun temps(): List<BlobInfo> =
        data.listFiles().orEmpty().filter { it.isFile && it.name.startsWith(BlobStore.TEMP_PREFIX) }
            .map { BlobInfo(it.name, it.length(), it.lastModified()) }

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
        return src.isFile && !dst.exists() && !File(data, to).exists() && src.renameTo(dst)
    }

    override fun openRead(name: String): RandomFile = open(name, "r")
    override fun openReadWrite(name: String): RandomFile = open(name, "rw")

    private fun open(name: String, mode: String): RandomFile {
        val f = fileOf(name)
        if (!f.isFile) throw IOException("$name is missing")
        val raf = RandomAccessFile(f, mode)
        return object : RandomFile {
            override val length: Long get() = raf.length()
            override fun read(pos: Long, buf: ByteArray, off: Int, len: Int): Int {
                raf.seek(pos)
                return raf.read(buf, off, len)
            }
            override fun write(pos: Long, buf: ByteArray, off: Int, len: Int) {
                raf.seek(pos)
                raf.write(buf, off, len)
            }
            override fun sync() = raf.fd.sync()
            override fun close() = raf.close()
        }
    }

    override fun delete(name: String): Boolean = fileOf(name).delete()

    override fun readKeyFile(): ByteArray? = File(dir, KeyFile.NAME).takeIf { it.isFile }?.readBytes()

    override fun writeKeyFile(bytes: ByteArray) {
        File(dir, KeyFile.NAME).writeBytes(bytes)
        prepare()
    }

    override fun freeSpace(): Long = dir.usableSpace
}
