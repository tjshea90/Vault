package com.tjshea.vault.core

import java.io.Closeable
import java.io.IOException
import java.io.OutputStream
import java.nio.ByteBuffer

/** One file in the vault folder, as the storage sees it (a random name, no extension). */
data class BlobInfo(val name: String, val length: Long, val lastModified: Long)

/** Positional access to one stored file. */
interface RandomFile : Closeable {
    val length: Long
    /** Reads up to [len] bytes at [pos]; returns the count, or -1 at the end. */
    fun read(pos: Long, buf: ByteArray, off: Int, len: Int): Int
    fun write(pos: Long, buf: ByteArray, off: Int, len: Int)
    fun sync()
    /** Cuts the file to [size] bytes. */
    fun truncate(size: Long)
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

    /** Renames a stored file (used to give a finished, checked file its real name); false when it could not. */
    fun rename(from: String, to: String): Boolean
    /** Unfinished files (names starting [TEMP_PREFIX]), left by a copy that was cut off. */
    fun temps(): List<BlobInfo>
    /** Makes sure the hiding is in place ([KeyFile.NOMEDIA] markers, the hidden data folder). Cheap. */
    fun prepare() {}
    /** Stored files still in an older place (1.0.3 kept them in the folder itself, not in [DATA_DIR]). */
    fun legacy(): List<String> = emptyList()
    /** Moves one of [legacy] (or a [named] file left in the folder itself) into [DATA_DIR], keeping its name. */
    fun relocate(name: String): Boolean = false

    /**
     * Hidden working files whose names start with [prefix] ([MOVING_PREFIX], [JOURNAL_PREFIX]), in [DATA_DIR] and
     * in the folder itself. [BlobInfo.name] is the bare name; [inRoot] says which are still in the folder itself.
     */
    fun named(prefix: String): List<BlobInfo> = emptyList()
    fun inRoot(name: String): Boolean = false

    /**
     * What Tj put straight into the vault folder with a file manager (File Manager+: Move, Paste): every file and
     * folder in it that is not the vault's own (not hidden, not a stored file), as a whole tree, each folder before
     * what is inside it. Vault hides them the next time it is open (Vault.takeInbox).
     */
    fun inbox(): List<InboxItem> = emptyList()
    /**
     * Moves the inbox file at [rel] into [DATA_DIR] as [name], by renaming it (instant); false when it cannot, or
     * when it no longer has [length] and [modified] (it is still being written).
     */
    fun adoptInbox(rel: String, name: String, length: Long, modified: Long): Boolean = false
    /** Reads an inbox file (when it cannot be renamed in, it is copied). */
    fun openInbox(rel: String): java.io.InputStream = throw IOException("Cannot read $rel")
    /** Deletes an inbox file once its copy in the vault is checked; true when it is gone. */
    fun deleteInbox(rel: String): Boolean = false
    /** Removes the inbox folder at [rel] if it is empty now; true when it is gone. */
    fun removeInboxDir(rel: String): Boolean = false

    /**
     * Moves the file at the plain path [path] into [DATA_DIR] as [name] by renaming it (instant, nothing copied);
     * false when this store has no plain paths or the file is on another disk.
     */
    fun moveInFile(path: String, name: String): Boolean = false

    /** Undoes [moveInFile] or [adoptInbox] for a file Vault could not take in: [name] goes back to [path] (never over a file). */
    fun moveOutFile(name: String, path: String): Boolean = false

    /** Puts [name] back at [rel] in the folder itself (see [moveOutFile]). */
    fun returnToInbox(name: String, rel: String): Boolean = false

    companion object {
        /** The hidden folder inside the vault folder that holds the stored files (from 1.0.4). */
        const val DATA_DIR = ".data"
        /** Files being written start with this; they get their real name only once checked. */
        const val TEMP_PREFIX = ".t-"
        /** A file being moved in by renaming it (1.1.0): its ends are being scrambled in place. Never deleted. */
        const val MOVING_PREFIX = ".m-"
        /** The sealed note (name, folder, length) written before a file is moved in, so a cut-off move finishes. */
        const val JOURNAL_PREFIX = ".j-"
        /** A second note with the length the file really had, when it changed between listing and moving. */
        const val FIX_PREFIX = ".k-"
        private val STORED = Regex("[0-9a-f]{20}")
        /** True for the first and last 8 bytes of a stored file, of any format, or of an encrypted folder's record. */
        fun isStored(head: ByteArray, tail: ByteArray): Boolean =
            head.contentEquals("TJVBLOB1".toByteArray()) || tail.contentEquals("TJVFOOT3".toByteArray()) || BoxFile.looksLike(head) || BoxRecord.looksLike(head)
        /** True for the name of a stored file (20 hex digits); anything else in the folder itself is Tj's. */
        fun isStoredName(name: String) = STORED.matches(name)
        /** True for a working file of the vault: [prefix] then a stored file's id (never a file of Tj's like ".j-notes"). */
        fun isWorkingName(name: String, prefix: String) = name.startsWith(prefix) && isStoredName(name.substring(prefix.length))
    }
}

/** One file or folder in the vault folder's inbox; [rel] is its path from the vault folder ("Trip/a.jpg"). */
class InboxItem(val rel: String, val isDir: Boolean, val length: Long, val lastModified: Long) {
    val name: String get() = rel.substringAfterLast('/')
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

        fun parseOrNull(b: ByteArray?): KeyFile? = b?.let { runCatching { parse(it) }.getOrNull() }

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
 * Formats v1 and v2 (1.0.3, 1.0.4), and every folder record: the stored file starts with a [SIZE]-byte header:
 *  0  "TJVBLOB1"            8
 *  8  kind (0 file, 1 folder) 1
 *  9  1 when the whole content is scrambled (v2), 0 for v1; then 2 zero bytes
 *  12 vault salt            16  (so one file alone, plus the code, is enough to recover it)
 *  28 content IV            16
 *  44 metadata nonce        12
 *  56 metadata length        4
 *  60 metadata (AES-GCM, bytes 0..44 as associated data: "v2\n<path>\n<modified ms>", or "v1\n..."),
 *     then random filler to [SIZE]
 * Then the content: all of it scrambled (v2), or only its first [Scrambler.SCRAMBLE_LEN] bytes (v1).
 * A rename rewrites only bytes [AAD_END]..[SIZE], so the IV and the kind survive a write cut off by
 * a power loss, and the content can still be recovered (Vault.load).
 */
class BlobHeader(
    val isDir: Boolean, val salt: ByteArray, val iv: ByteArray, val path: String, val modified: Long, val full: Boolean = true,
) {
    companion object {
        const val SIZE = 2048
        private val MAGIC = "TJVBLOB1".toByteArray()
        const val AAD_END = 44
        const val MAX_PATH_BYTES = 1800

        fun parse(b: ByteArray, key: ByteArray): BlobHeader {
            if (b.size < SIZE || !b.copyOfRange(0, 8).contentEquals(MAGIC)) throw IOException("Not a vault file")
            val len = b.readIntAt(56)
            if (len < Gcm.TAG || 60 + len > SIZE) throw IOException("Bad vault file header")
            val meta = Gcm.open(key, b.copyOfRange(44, 56), b.copyOfRange(60, 60 + len), b.copyOfRange(0, AAD_END))
            val text = String(meta, Charsets.UTF_8)
            val parts = text.split('\n')
            if (parts.size < 3 || (parts[0] != "v1" && parts[0] != "v2")) throw IOException("Unknown vault file version")
            val full = parts[0] == "v2"
            if (full != (b[9].toInt() == 1)) throw IOException("Bad vault file header")
            return BlobHeader(b[8].toInt() == 1, b.copyOfRange(12, 28), b.copyOfRange(28, 44), parts[1], parts[2].toLongOrNull() ?: 0L, full)
        }

        /** What a header says without the key: kind, whole-content flag, salt, IV (to rescue a damaged one). */
        class Peek(val isDir: Boolean, val full: Boolean, val salt: ByteArray, val iv: ByteArray)

        fun peek(b: ByteArray): Peek? {
            if (!looksLike(b) || b.size < AAD_END) return null
            if (b[8].toInt() !in 0..1 || b[9].toInt() !in 0..1 || b[10].toInt() != 0 || b[11].toInt() != 0) return null
            return Peek(b[8].toInt() == 1, b[9].toInt() == 1, b.copyOfRange(12, 28), b.copyOfRange(28, 44))
        }

        /** True when [b] starts like a vault file (cheap check, no key needed). */
        fun looksLike(b: ByteArray): Boolean = b.size >= 8 && b.copyOfRange(0, 8).contentEquals(MAGIC)
    }

    fun withPath(newPath: String, newModified: Long = modified) = BlobHeader(isDir, salt, iv, newPath, newModified, full)

    fun bytes(key: ByteArray): ByteArray {
        val pathBytes = path.toByteArray(Charsets.UTF_8)
        if (pathBytes.size > MAX_PATH_BYTES) throw IOException("The name or folder path is too long")
        val b = Rand.bytes(SIZE)
        MAGIC.copyInto(b)
        b[8] = if (isDir) 1 else 0
        b[9] = if (full) 1 else 0; b[10] = 0; b[11] = 0
        salt.copyInto(b, 12)
        iv.copyInto(b, 28)
        val nonce = Rand.bytes(Gcm.NONCE)
        nonce.copyInto(b, 44)
        val sealed = Gcm.seal(key, nonce, "${if (full) "v2" else "v1"}\n$path\n$modified".toByteArray(Charsets.UTF_8), b.copyOfRange(0, AAD_END))
        b.writeIntAt(56, sealed.size)
        sealed.copyInto(b, 60)
        return b
    }
}

/**
 * Format v3 (from 1.1.0), files only: the content comes first, as it is except its first [HEAD] and last [TAIL]
 * bytes (XORed with the file's pad, see LightScrambler), then a [SIZE]-byte footer at the very end:
 *  0    kind, always 0 (a file)                         1
 *  1    state: 0 done, 1 being scrambled in place        1   (not sealed: flipped by one byte write)
 *  2    3 (the format)                                   1
 *  3    0                                                1
 *  4    vault salt                                      16
 *  20   pad IV                                          16
 *  36   content length L                                 8
 *  44   H = head(L)                                      4
 *  48   T = tail(L)                                      4
 *  52   B, length of the backup copy before the footer   4   (0, or H + T)
 *  56   metadata nonce                                  12
 *  68   metadata length                                  4
 *  72   metadata (AES-GCM; associated data: bytes 0..56 with byte 1 as 0): "v3\n<path>\n<modified ms>"
 *  ...  random filler
 *  2040 "TJVFOOT3"                                       8
 * The whole stored file is L + B + [SIZE] bytes. Moving a file in renames it into the data folder, then
 * (Vault.adopt): the scrambled head and tail are appended as a backup with the footer in state 1, written over
 * the head and tail, state set to 0, and the backup dropped again (a new footer at L, then the file cut there).
 * A move cut off at any point finishes from the backup, never scrambling anything twice. A rename rewrites only
 * bytes [AAD_END]..2040.
 */
class BlobFooter(
    val salt: ByteArray, val iv: ByteArray, val length: Long, val backup: Int, val state: Int, val path: String, val modified: Long,
) {
    companion object {
        const val SIZE = 2048
        const val HEAD = 1024 * 1024
        const val TAIL = 256 * 1024
        const val AAD_END = 56
        const val META_END = SIZE - 8
        const val MAX_PATH_BYTES = 1800
        private val MAGIC = "TJVFOOT3".toByteArray()

        fun head(length: Long): Long = minOf(length, HEAD.toLong())
        fun tail(length: Long): Long = minOf(length - head(length), TAIL.toLong())

        /** True when [b] (the last [SIZE] bytes of a stored file) ends like a v3 footer. */
        fun looksLike(b: ByteArray): Boolean =
            b.size >= SIZE && (0 until 8).all { b[META_END + it] == MAGIC[it] }

        private fun aad(b: ByteArray): ByteArray = b.copyOfRange(0, AAD_END).also { it[1] = 0 }

        /** What a footer says without the key (to finish a cut-off move, or rescue a damaged name). */
        class Peek(val state: Int, val salt: ByteArray, val iv: ByteArray, val length: Long, val backup: Int)

        fun peek(b: ByteArray): Peek? {
            if (!looksLike(b)) return null
            if (b[0].toInt() != 0 || b[1].toInt() !in 0..1 || b[2].toInt() != 3 || b[3].toInt() != 0) return null
            val l = ByteBuffer.wrap(b, 36, 8).long
            if (l < 0) return null
            val h = b.readIntAt(44).toLong()
            val t = b.readIntAt(48).toLong()
            val bk = b.readIntAt(52)
            if (h != head(l) || t != tail(l) || (bk != 0 && bk.toLong() != h + t)) return null
            return Peek(b[1].toInt(), b.copyOfRange(4, 20), b.copyOfRange(20, 36), l, bk)
        }

        fun parse(b: ByteArray, key: ByteArray): BlobFooter {
            val p = peek(b) ?: throw IOException("Not a vault file")
            val len = b.readIntAt(68)
            if (len < Gcm.TAG || 72 + len > META_END) throw IOException("Bad vault file footer")
            val meta = Gcm.open(key, b.copyOfRange(56, 68), b.copyOfRange(72, 72 + len), aad(b))
            val parts = String(meta, Charsets.UTF_8).split('\n')
            if (parts.size < 3 || parts[0] != "v3") throw IOException("Unknown vault file version")
            return BlobFooter(p.salt, p.iv, p.length, p.backup, p.state, parts[1], parts[2].toLongOrNull() ?: 0L)
        }
    }

    fun with(path: String = this.path, modified: Long = this.modified, backup: Int = this.backup, state: Int = this.state) =
        BlobFooter(salt, iv, length, backup, state, path, modified)

    fun bytes(key: ByteArray): ByteArray {
        val pathBytes = path.toByteArray(Charsets.UTF_8)
        if (pathBytes.size > MAX_PATH_BYTES) throw IOException("The name or folder path is too long")
        val b = Rand.bytes(SIZE)
        b[0] = 0; b[1] = state.toByte(); b[2] = 3; b[3] = 0
        salt.copyInto(b, 4)
        iv.copyInto(b, 20)
        ByteBuffer.wrap(b, 36, 8).putLong(length)
        b.writeIntAt(44, head(length).toInt())
        b.writeIntAt(48, tail(length).toInt())
        b.writeIntAt(52, backup)
        val nonce = Rand.bytes(Gcm.NONCE)
        nonce.copyInto(b, 56)
        val sealed = Gcm.seal(key, nonce, "v3\n$path\n$modified".toByteArray(Charsets.UTF_8), aad(b))
        b.writeIntAt(68, sealed.size)
        sealed.copyInto(b, 72)
        MAGIC.copyInto(b, META_END)
        return b
    }
}

/**
 * The note written before a file is moved in: where it goes in the vault, its length, and the IV its scrambling
 * will use (so a cut-off backup can be told from the file's own bytes). Sealed with the vault key.
 */
class MoveJournal(val path: String, val modified: Long, val length: Long, val iv: ByteArray? = null) {
    companion object {
        fun parse(b: ByteArray, key: ByteArray): MoveJournal {
            val parts = String(Gcm.openPacked(key, b), Charsets.UTF_8).split('\n')
            if (parts.size < 4 || (parts[0] != "j1" && parts[0] != "j2")) throw IOException("Bad move note")
            val iv = if (parts[0] == "j2" && parts.size > 4 && parts[4].length == 32) hexToBytes(parts[4]) else null
            return MoveJournal(parts[1], parts[2].toLong(), parts[3].toLong(), iv)
        }
    }
    fun with(length: Long) = MoveJournal(path, modified, length, iv)
    fun bytes(key: ByteArray): ByteArray =
        Gcm.sealPacked(key, "j2\n$path\n$modified\n$length\n${iv?.let { bytesToHex(it) } ?: ""}".toByteArray(Charsets.UTF_8))
}
