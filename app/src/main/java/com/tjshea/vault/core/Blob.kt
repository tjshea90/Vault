package com.tjshea.vault.core

import java.io.Closeable
import java.io.IOException
import java.io.OutputStream

/** One file in the vault folder, as the storage sees it (a random name, no extension). */
data class BlobInfo(val name: String, val length: Long, val lastModified: Long)

/** Positional access to one stored file. */
interface RandomFile : Closeable {
    val length: Long
    /** Reads up to [len] bytes at [pos]; returns the count, or -1 at the end. */
    fun read(pos: Long, buf: ByteArray, off: Int, len: Int): Int
    fun write(pos: Long, buf: ByteArray, off: Int, len: Int)
    fun sync()
}

/** A new stored file being written from the start. [sync] flushes it to the disk. */
abstract class BlobOutput : OutputStream() {
    abstract fun sync()
}

/**
 * Where the scrambled files live. On the tablet: a folder Tj picked on shared storage (SafBlobStore),
 * so the files survive an uninstall. In tests: a plain directory (FileBlobStore).
 */
interface BlobStore {
    fun list(): List<BlobInfo>
    fun create(name: String): BlobOutput
    fun openRead(name: String): RandomFile
    fun openReadWrite(name: String): RandomFile
    fun delete(name: String): Boolean
    /** The small key file (salt and code check); null when the folder holds no vault. */
    fun readKeyFile(): ByteArray?
    fun writeKeyFile(bytes: ByteArray)
    /** Free bytes where the files are written, or -1 when it cannot be told. */
    fun freeSpace(): Long
    /** A short name of the place, for the screen. */
    val label: String
}

/**
 * The key file (named [NAME] in the vault folder): magic, iterations, salt, code check.
 * It holds no key: without the recovery code it says nothing.
 */
class KeyFile(val iterations: Int, val salt: ByteArray, val verifier: ByteArray) {
    companion object {
        const val NAME = ".vk"
        const val NOMEDIA = ".nomedia"
        private val MAGIC = "TJVKEY01".toByteArray()
        private const val SIZE = 8 + 4 + 16 + 32

        fun create(code: String): Pair<KeyFile, VaultKeys> {
            val salt = Rand.bytes(16)
            val keys = VaultKeys.derive(code, salt)
            return KeyFile(VaultKeys.ITERATIONS, salt, keys.verifier) to keys
        }

        fun parse(b: ByteArray): KeyFile {
            if (b.size < SIZE || !b.copyOfRange(0, 8).contentEquals(MAGIC)) throw IOException("Not a vault key file")
            return KeyFile(b.readIntAt(8), b.copyOfRange(12, 28), b.copyOfRange(28, 60))
        }
    }

    fun bytes(): ByteArray {
        val b = ByteArray(SIZE)
        MAGIC.copyInto(b)
        b.writeIntAt(8, iterations)
        salt.copyInto(b, 12)
        verifier.copyInto(b, 28)
        return b
    }

    /** The keys for [code] when it is this vault's code, else null. */
    fun unlock(code: String): VaultKeys? = VaultKeys.derive(code, salt, iterations).takeIf { it.matches(verifier) }
}

/**
 * Every stored file starts with a [SIZE]-byte header:
 *  0  "TJVBLOB1"            8
 *  8  kind (0 file, 1 folder) 1, then 3 zero bytes
 *  12 vault salt            16  (so one file alone, plus the code, is enough to recover it)
 *  28 content IV            16
 *  44 metadata nonce        12
 *  56 metadata length        4
 *  60 metadata (AES-GCM: "v1\n<path>\n<modified ms>"), then random filler to [SIZE]
 * Then the content, whose first [Scrambler.SCRAMBLE_LEN] bytes are scrambled.
 */
class BlobHeader(val isDir: Boolean, val salt: ByteArray, val iv: ByteArray, val path: String, val modified: Long) {
    companion object {
        const val SIZE = 2048
        private val MAGIC = "TJVBLOB1".toByteArray()
        private const val AAD_END = 44
        const val MAX_PATH_BYTES = 1800

        fun parse(b: ByteArray, key: ByteArray): BlobHeader {
            if (b.size < SIZE || !b.copyOfRange(0, 8).contentEquals(MAGIC)) throw IOException("Not a vault file")
            val len = b.readIntAt(56)
            if (len < Gcm.TAG || 60 + len > SIZE) throw IOException("Bad vault file header")
            val meta = Gcm.open(key, b.copyOfRange(44, 56), b.copyOfRange(60, 60 + len), b.copyOfRange(0, AAD_END))
            val text = String(meta, Charsets.UTF_8)
            val parts = text.split('\n')
            if (parts.size < 3 || parts[0] != "v1") throw IOException("Unknown vault file version")
            return BlobHeader(b[8].toInt() == 1, b.copyOfRange(12, 28), b.copyOfRange(28, 44), parts[1], parts[2].toLongOrNull() ?: 0L)
        }

        /** True when [b] starts like a vault file (cheap check, no key needed). */
        fun looksLike(b: ByteArray): Boolean = b.size >= 8 && b.copyOfRange(0, 8).contentEquals(MAGIC)
    }

    fun withPath(newPath: String, newModified: Long = modified) = BlobHeader(isDir, salt, iv, newPath, newModified)

    fun bytes(key: ByteArray): ByteArray {
        val pathBytes = path.toByteArray(Charsets.UTF_8)
        if (pathBytes.size > MAX_PATH_BYTES) throw IOException("The name or folder path is too long")
        val b = Rand.bytes(SIZE)
        MAGIC.copyInto(b)
        b[8] = if (isDir) 1 else 0
        b[9] = 0; b[10] = 0; b[11] = 0
        salt.copyInto(b, 12)
        iv.copyInto(b, 28)
        val nonce = Rand.bytes(Gcm.NONCE)
        nonce.copyInto(b, 44)
        val sealed = Gcm.seal(key, nonce, "v1\n$path\n$modified".toByteArray(Charsets.UTF_8), b.copyOfRange(0, AAD_END))
        b.writeIntAt(56, sealed.size)
        sealed.copyInto(b, 60)
        return b
    }
}
