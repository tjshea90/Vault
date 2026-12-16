package com.tjshea.vault.core

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile

/** A vault folder reached with plain file paths (tests, and any place the app can read directly). */
class FileBlobStore(val dir: File) : BlobStore {
    init {
        dir.mkdirs()
    }

    override val label: String get() = dir.name

    override fun list(): List<BlobInfo> =
        dir.listFiles().orEmpty()
            .filter { it.isFile && !it.name.startsWith(".") }
            .map { BlobInfo(it.name, it.length(), it.lastModified()) }

    override fun create(name: String): BlobOutput {
        val f = File(dir, name)
        if (f.exists()) throw IOException("$name exists")
        val out = FileOutputStream(f)
        return object : BlobOutput() {
            override fun write(b: Int) = out.write(b)
            override fun write(b: ByteArray, off: Int, len: Int) = out.write(b, off, len)
            override fun flush() = out.flush()
            override fun sync() { out.flush(); out.fd.sync() }
            override fun close() = out.close()
        }
    }

    override fun openRead(name: String): RandomFile = open(name, "r")
    override fun openReadWrite(name: String): RandomFile = open(name, "rw")

    private fun open(name: String, mode: String): RandomFile {
        val f = File(dir, name)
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

    override fun delete(name: String): Boolean = File(dir, name).delete()

    override fun readKeyFile(): ByteArray? = File(dir, KeyFile.NAME).takeIf { it.isFile }?.readBytes()

    override fun writeKeyFile(bytes: ByteArray) {
        File(dir, KeyFile.NAME).writeBytes(bytes)
        File(dir, KeyFile.NOMEDIA).let { if (!it.exists()) it.writeBytes(ByteArray(0)) }
    }

    override fun freeSpace(): Long = dir.usableSpace
}
