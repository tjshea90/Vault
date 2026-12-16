package com.tjshea.vault.core

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.Locale
import java.util.zip.CRC32

class CancelledException : IOException("Cancelled")
class NoSpaceException(msg: String) : IOException(msg)
class WrongCodeException : IOException("That recovery code does not open this vault")
class NoVaultException : IOException("No vault in this folder")

/** One file or folder as Tj sees it. A folder with [blob] null exists only because files sit inside it. */
class Entry(
    val blob: String?,
    val isDir: Boolean,
    val path: String,
    val size: Long,
    val modified: Long,
    val blobLength: Long,
    val blobModified: Long,
    val iv: ByteArray?,
) {
    val name: String get() = path.substringAfterLast('/')
    val parent: String get() = parentOf(path)
    val lowerName: String by lazy { name.lowercase(Locale.ROOT) }
}

fun parentOf(path: String): String = if ('/' in path) path.substringBeforeLast('/') else ""
fun childPath(dir: String, name: String): String = if (dir.isEmpty()) name else "$dir/$name"
fun isInside(path: String, dir: String): Boolean = dir.isEmpty() || path == dir || path.startsWith("$dir/")

/** Reads a file's real content at any position, unscrambling on the fly. */
class ContentReader(private val file: RandomFile, private val scrambler: Scrambler, val size: Long) : AutoCloseable {
    fun read(pos: Long, buf: ByteArray, off: Int, len: Int): Int {
        if (pos >= size) return -1
        val want = minOf(len.toLong(), size - pos).toInt()
        var done = 0
        while (done < want) {
            val n = file.read(BlobHeader.SIZE + pos + done, buf, off + done, want - done)
            if (n <= 0) break
            done += n
        }
        if (done <= 0) return -1
        scrambler.apply(pos, buf, off, done)
        return done
    }

    fun inputStream(): InputStream = object : InputStream() {
        private var pos = 0L
        private var mark = 0L
        override fun read(): Int {
            val b = ByteArray(1)
            return if (read(b, 0, 1) <= 0) -1 else b[0].toInt() and 0xff
        }
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            val n = this@ContentReader.read(pos, b, off, len)
            if (n > 0) pos += n
            return n
        }
        override fun skip(n: Long): Long {
            val s = minOf(maxOf(n, 0L), size - pos)
            pos += s
            return s
        }
        override fun available(): Int = minOf(Int.MAX_VALUE.toLong(), size - pos).toInt()
        override fun markSupported() = true
        override fun mark(readlimit: Int) { mark = pos }
        override fun reset() { pos = mark }
        override fun close() = this@ContentReader.close()
    }

    override fun close() = file.close()
}

/**
 * The vault: an index of every stored file (built from the headers, cached), and every operation on it.
 * Plain Kotlin, no Android, so the whole of it, recovery included, is tested on the JVM.
 * Copying runs outside the index lock, so the screen never waits behind a long import.
 */
class Vault private constructor(val store: BlobStore, val keys: VaultKeys, private val salt: ByteArray) {

    companion object {
        private const val BUF = 128 * 1024
        private const val SPACE_MARGIN = 16L * 1024 * 1024

        /** A new vault in an empty (or non-vault) folder. Returns it and its recovery code's keys. */
        fun create(store: BlobStore, typed: String): Vault {
            val code = RecoveryCode.normalize(typed) ?: throw IOException("Bad recovery code")
            if (store.readKeyFile() != null) throw IOException("This folder already holds a vault")
            val (kf, keys) = KeyFile.create(code)
            store.writeKeyFile(kf.bytes())
            return Vault(store, keys, kf.salt).also { it.load(null) }
        }

        /** Opens with the recovery code. Rebuilds the key file from the files themselves if it was lost. */
        fun openWithCode(store: BlobStore, typed: String, cache: ByteArray? = null): Vault {
            val code = RecoveryCode.normalize(typed) ?: throw WrongCodeException()
            val raw = store.readKeyFile()
            if (raw != null) {
                val kf = KeyFile.parse(raw)
                val keys = kf.unlock(code) ?: throw WrongCodeException()
                return Vault(store, keys, kf.salt).also { it.load(cache) }
            }
            // No key file: take the salt from a stored file and prove the code on it.
            val header = ByteArray(BlobHeader.SIZE)
            for (b in store.list()) {
                if (b.length < BlobHeader.SIZE) continue
                val ok = runCatching { store.openRead(b.name).use { readFully(it, 0, header) } }.getOrDefault(false)
                if (!ok || !BlobHeader.looksLike(header)) continue
                val salt = header.copyOfRange(12, 28)
                val keys = VaultKeys.derive(code, salt)
                if (runCatching { BlobHeader.parse(header, keys.enc) }.isFailure) throw WrongCodeException()
                store.writeKeyFile(KeyFile(VaultKeys.ITERATIONS, salt, keys.verifier).bytes())
                return Vault(store, keys, salt).also { it.load(cache) }
            }
            throw NoVaultException()
        }

        /** Opens with keys the app kept (behind the PIN). Refuses a folder that holds another vault. */
        fun openWithKeys(store: BlobStore, keys: VaultKeys, cache: ByteArray? = null): Vault {
            val raw = store.readKeyFile() ?: throw NoVaultException()
            val kf = KeyFile.parse(raw)
            if (!keys.matches(kf.verifier)) throw WrongCodeException()
            return Vault(store, keys, kf.salt).also { it.load(cache) }
        }

        internal fun readFully(f: RandomFile, pos: Long, buf: ByteArray): Boolean {
            var done = 0
            while (done < buf.size) {
                val n = f.read(pos + done, buf, done, buf.size - done)
                if (n <= 0) return false
                done += n
            }
            return true
        }

        fun sanitizeName(raw: String): String {
            val s = raw.map { c -> if (c == '/' || c == '\\' || c.code < 32 || c == '\u007f') '_' else c }
                .joinToString("").trim().take(200)
            return when (s) {
                "", ".", ".." -> "unnamed"
                else -> s
            }
        }
    }

    private val lock = Any()
    private var byPath = HashMap<String, Entry>()
    private var kids: Map<String, List<Entry>> = emptyMap()
    private var implicitDirs: Map<String, Entry> = emptyMap()
    private var lowerTaken: Set<String> = emptySet()
    private val reserved = HashSet<String>()

    /** Stored files this vault could not read (another vault's, or damaged). */
    @Volatile var unreadable = 0
        private set
    @Volatile var version = 0
        private set
    /** Called after every change, on the thread that made it. */
    @Volatile var onChange: (() -> Unit)? = null

    // ---------------------------------------------------------------- index

    /** Builds the index; [cache] is a previous [cacheBytes] (it only saves reading headers). */
    fun load(cache: ByteArray?) {
        val cached = HashMap<String, Entry>()
        if (cache != null) runCatching { parseCache(String(Gcm.openPacked(keys.enc, cache), Charsets.UTF_8), cached) }
        val fresh = HashMap<String, Entry>()
        var bad = 0
        val header = ByteArray(BlobHeader.SIZE)
        for (b in store.list()) {
            val c = cached[b.name]
            val e = if (c != null && c.blobLength == b.length && c.blobModified == b.lastModified) c else {
                if (b.length < BlobHeader.SIZE) { bad++; continue }
                val h = runCatching {
                    store.openRead(b.name).use { f -> if (!readFully(f, 0, header)) null else BlobHeader.parse(header, keys.enc) }
                }.getOrNull()
                if (h == null) { bad++; continue }
                Entry(b.name, h.isDir, h.path, if (h.isDir) 0 else b.length - BlobHeader.SIZE, h.modified, b.length, b.lastModified, h.iv)
            }
            var e2 = e
            val key = e.path
            if (fresh.containsKey(key)) {
                val existing = fresh[key]!!
                // A folder record twice: keep one. A real name clash (an interrupted copy): show both.
                if (existing.isDir && e.isDir) { continue }
                var n = 2
                var p: String
                do { p = numbered(key, n++) } while (fresh.containsKey(p))
                e2 = Entry(e.blob, e.isDir, p, e.size, e.modified, e.blobLength, e.blobModified, e.iv)
            }
            fresh[e2.path] = e2
        }
        synchronized(lock) {
            byPath = fresh
            unreadable = bad
            rebuildLocked()
        }
    }

    private fun parseCache(text: String, into: HashMap<String, Entry>) {
        for (line in text.lineSequence()) {
            val p = line.split('\t')
            if (p.size < 7) continue
            val iv = if (p[5].isEmpty()) null else hexToBytes(p[5])
            val isDir = p[3] == "1"
            val len = p[1].toLong()
            into[p[0]] = Entry(p[0], isDir, p[6], if (isDir) 0 else len - BlobHeader.SIZE, p[4].toLong(), len, p[2].toLong(), iv)
        }
    }

    /** The index, sealed with the vault key, for the app's private cache. */
    fun cacheBytes(): ByteArray {
        val sb = StringBuilder()
        synchronized(lock) {
            for (e in byPath.values) {
                val blob = e.blob ?: continue
                sb.append(blob).append('\t').append(e.blobLength).append('\t').append(e.blobModified).append('\t')
                    .append(if (e.isDir) '1' else '0').append('\t').append(e.modified).append('\t')
                    .append(e.iv?.let { bytesToHex(it) } ?: "").append('\t').append(e.path).append('\n')
            }
        }
        return Gcm.sealPacked(keys.enc, sb.toString().toByteArray(Charsets.UTF_8))
    }

    private fun rebuildLocked() {
        val k = HashMap<String, ArrayList<Entry>>()
        val implicit = HashMap<String, Entry>()
        for (e in byPath.values) {
            k.getOrPut(e.parent) { ArrayList() }.add(e)
            var p = e.parent
            while (p.isNotEmpty()) {
                val explicit = byPath[p]
                if (explicit != null && explicit.isDir) break
                if (implicit.containsKey(p)) break
                val d = Entry(null, true, p, 0, e.modified, 0, 0, null)
                implicit[p] = d
                k.getOrPut(d.parent) { ArrayList() }.add(d)
                p = d.parent
            }
        }
        kids = k
        implicitDirs = implicit
        val taken = HashSet<String>(byPath.size + implicit.size)
        for (p in byPath.keys) taken.add(p.lowercase(Locale.ROOT))
        for (p in implicit.keys) taken.add(p.lowercase(Locale.ROOT))
        lowerTaken = taken
        version++
    }

    private fun changed() {
        onChange?.invoke()
    }

    fun children(dir: String): List<Entry> = synchronized(lock) { kids[dir] ?: emptyList() }

    fun entry(path: String): Entry? = synchronized(lock) { byPath[path] ?: implicitDirs[path] }

    fun exists(path: String): Boolean = path.isEmpty() || entry(path) != null

    fun isDir(path: String): Boolean = path.isEmpty() || entry(path)?.isDir == true

    /** Every file and folder under [dir] (not [dir] itself). */
    fun descendants(dir: String): List<Entry> = synchronized(lock) {
        val out = ArrayList<Entry>()
        for (e in byPath.values) if (e.path != dir && isInside(e.path, dir)) out.add(e)
        for (e in implicitDirs.values) if (e.path != dir && isInside(e.path, dir)) out.add(e)
        out
    }

    fun allFolders(): List<String> = synchronized(lock) {
        (byPath.values.filter { it.isDir }.map { it.path } + implicitDirs.keys).sorted()
    }

    fun search(query: String, limit: Int = 1000): List<Entry> {
        val q = query.trim().lowercase(Locale.ROOT)
        if (q.isEmpty()) return emptyList()
        val out = ArrayList<Entry>()
        synchronized(lock) {
            for (e in byPath.values) { if (e.lowerName.contains(q)) { out.add(e); if (out.size >= limit) break } }
            for (e in implicitDirs.values) { if (out.size < limit && e.lowerName.contains(q)) out.add(e) }
        }
        return out
    }

    fun count(): Int = synchronized(lock) { byPath.size }

    fun totalBytes(): Long = synchronized(lock) { byPath.values.sumOf { it.size } }

    // ---------------------------------------------------------------- names

    private fun numbered(path: String, n: Int): String {
        val dir = parentOf(path)
        val name = path.substringAfterLast('/')
        val dot = name.lastIndexOf('.')
        val nn = if (dot > 0) "${name.substring(0, dot)} ($n)${name.substring(dot)}" else "$name ($n)"
        return childPath(dir, nn)
    }

    /** A free path for [name] in [dir], reserved until [release]. */
    private fun reservePath(dir: String, name: String, except: String? = null): String = synchronized(lock) {
        val base = childPath(dir, sanitizeName(name))
        var p = base
        var n = 2
        while (true) {
            val low = p.lowercase(Locale.ROOT)
            val free = (low !in lowerTaken || (except != null && low == except.lowercase(Locale.ROOT))) && low !in reserved
            if (free) break
            p = numbered(base, n++)
        }
        if (p.toByteArray(Charsets.UTF_8).size > BlobHeader.MAX_PATH_BYTES) throw IOException("The folder path is too long")
        reserved.add(p.lowercase(Locale.ROOT))
        p
    }

    private fun release(path: String) = synchronized(lock) { reserved.remove(path.lowercase(Locale.ROOT)) }

    private fun newBlobName(): String = Rand.hex(10)

    private fun put(e: Entry) = synchronized(lock) { byPath[e.path] = e; rebuildLocked() }

    // ---------------------------------------------------------------- import / export

    /**
     * Copies [input] into the vault as [name] in [dir], then reads the stored copy back and checks it
     * byte for byte (CRC32 and length) before returning. On any failure the stored copy is removed and
     * the error is thrown, so the caller deletes the original only after this returns.
     */
    fun importStream(
        dir: String, name: String, input: InputStream, expectedSize: Long, modified: Long,
        progress: (Int) -> Unit = {}, cancelled: () -> Boolean = { false },
    ): Entry {
        val free = store.freeSpace()
        if (free >= 0 && expectedSize >= 0 && free < expectedSize + BlobHeader.SIZE + SPACE_MARGIN) {
            throw NoSpaceException("Not enough free space for $name")
        }
        val path = reservePath(dir, name)
        try {
            val e = writeBlob(path, input, expectedSize, modified, progress, cancelled)
            put(e)
            changed()
            return e
        } finally {
            release(path)
        }
    }

    /**
     * Replaces the content of the file at [path] (the file-manager access writes this way). The new copy is
     * written and checked first; only then is the old one removed.
     */
    fun overwrite(
        path: String, input: InputStream, expectedSize: Long, modified: Long,
        progress: (Int) -> Unit = {}, cancelled: () -> Boolean = { false },
    ): Entry {
        val old = entry(path) ?: throw IOException("It is gone")
        if (old.isDir) throw IOException("That is a folder")
        val free = store.freeSpace()
        if (free >= 0 && expectedSize >= 0 && free < expectedSize + BlobHeader.SIZE + SPACE_MARGIN) {
            throw NoSpaceException("Not enough free space for ${old.name}")
        }
        val e = writeBlob(path, input, expectedSize, modified, progress, cancelled)
        old.blob?.let { runCatching { store.delete(it) } }
        put(e)
        changed()
        return e
    }

    private fun writeBlob(
        path: String, input: InputStream, expectedSize: Long, modified: Long,
        progress: (Int) -> Unit, cancelled: () -> Boolean,
    ): Entry {
        val name = path.substringAfterLast('/')
        val blob = newBlobName()
        var created = false
        try {
            val iv = Rand.bytes(16)
            val scr = Scrambler(keys.enc, iv, Long.MAX_VALUE)
            val crc = CRC32()
            var total = 0L
            store.create(blob).use { out ->
                created = true
                out.write(BlobHeader(false, salt, iv, path, modified).bytes(keys.enc))
                val buf = ByteArray(BUF)
                while (true) {
                    if (cancelled()) throw CancelledException()
                    val n = input.read(buf)
                    if (n < 0) break
                    if (n == 0) continue
                    crc.update(buf, 0, n)
                    scr.apply(total, buf, 0, n)
                    out.write(buf, 0, n)
                    total += n
                    progress(n)
                }
                out.sync()
            }
            if (expectedSize >= 0 && total != expectedSize) throw IOException("Only part of $name could be read")
            val check = checkContent(blob, iv, total)
            if (check != crc.value) throw IOException("The stored copy of $name did not match; the original was kept")
            return Entry(blob, false, path, total, modified, total + BlobHeader.SIZE, -1, iv)
        } catch (t: Throwable) {
            if (created) runCatching { store.delete(blob) }
            throw t
        }
    }

    /** CRC32 of the real content of a stored file, read back from the disk. Throws if it is short. */
    private fun checkContent(blob: String, iv: ByteArray, size: Long): Long {
        val crc = CRC32()
        store.openRead(blob).use { f ->
            if (f.length != size + BlobHeader.SIZE) throw IOException("The stored copy has the wrong size")
            ContentReader(f, Scrambler(keys.enc, iv, size), size).let { r ->
                val buf = ByteArray(BUF)
                var pos = 0L
                while (pos < size) {
                    val n = r.read(pos, buf, 0, buf.size)
                    if (n <= 0) throw IOException("The stored copy is short")
                    crc.update(buf, 0, n)
                    pos += n
                }
            }
        }
        return crc.value
    }

    fun reader(e: Entry): ContentReader {
        val blob = e.blob ?: throw IOException("Not a file")
        val iv = e.iv ?: throw IOException("Not a file")
        val f = store.openRead(blob)
        return ContentReader(f, Scrambler(keys.enc, iv, e.size), e.size)
    }

    /** Writes the real content of [e] to [out]; returns its CRC32 (the caller compares it with what landed). */
    fun exportTo(e: Entry, out: OutputStream, progress: (Int) -> Unit = {}, cancelled: () -> Boolean = { false }): Long {
        val crc = CRC32()
        reader(e).use { r ->
            val buf = ByteArray(BUF)
            var pos = 0L
            while (pos < e.size) {
                if (cancelled()) throw CancelledException()
                val n = r.read(pos, buf, 0, buf.size)
                if (n <= 0) throw IOException("${e.name} is shorter than it should be")
                crc.update(buf, 0, n)
                out.write(buf, 0, n)
                pos += n
                progress(n)
            }
        }
        out.flush()
        return crc.value
    }

    /** The CRC32 of a file's real content (for checking an export). */
    fun contentCrc(e: Entry): Long = checkContent(e.blob ?: throw IOException("Not a file"), e.iv!!, e.size)

    // ---------------------------------------------------------------- folders, rename, move, copy, delete

    fun mkdir(dir: String, name: String): Entry {
        val path = reservePath(dir, name)
        try {
            val e = writeDirRecord(path)
            changed()
            return e
        } finally {
            release(path)
        }
    }

    private fun writeDirRecord(path: String): Entry {
        val blob = newBlobName()
        val now = System.currentTimeMillis()
        store.create(blob).use { out ->
            out.write(BlobHeader(true, salt, Rand.bytes(16), path, now).bytes(keys.enc))
            out.sync()
        }
        val e = Entry(blob, true, path, 0, now, BlobHeader.SIZE.toLong(), -1, null)
        put(e)
        return e
    }

    /** Points a stored file at a new path by rewriting only its header. */
    private fun repoint(e: Entry, newPath: String): Entry {
        val blob = e.blob ?: return Entry(null, true, newPath, 0, e.modified, 0, 0, null)
        val iv = e.iv ?: ByteArray(16)
        store.openReadWrite(blob).use { f ->
            val h = BlobHeader(e.isDir, salt, iv, newPath, e.modified).bytes(keys.enc)
            f.write(0, h, 0, h.size)
            f.sync()
        }
        return Entry(blob, e.isDir, newPath, e.size, e.modified, e.blobLength, -1, e.iv)
    }

    /** Renames a file or folder; returns its new path. */
    fun rename(path: String, newName: String): String {
        val e = entry(path) ?: throw IOException("It is gone")
        val clean = sanitizeName(newName)
        if (clean == e.name) return path
        val target = reservePath(e.parent, clean, except = path)
        try {
            moveTree(e, target)
            changed()
            return target
        } finally {
            release(target)
        }
    }

    private fun moveTree(e: Entry, target: String) {
        val all = if (e.isDir) descendants(e.path) + e else listOf(e)
        val moved = ArrayList<Pair<String, Entry>>()
        for (x in all) {
            val np = target + x.path.substring(e.path.length)
            if (x.blob != null) moved.add(x.path to repoint(x, np))
            else moved.add(x.path to x) // implicit folder: follows its files
        }
        synchronized(lock) {
            for ((old, ne) in moved) {
                byPath.remove(old)
                if (ne.blob != null) byPath[ne.path] = ne
            }
            rebuildLocked()
        }
    }

    /** Moves each path into [destDir]; returns how many moved. Skips a folder moved into itself. */
    fun move(paths: List<String>, destDir: String): Int {
        if (!isDir(destDir)) throw IOException("That folder is gone")
        var n = 0
        for (p in paths) {
            val e = entry(p) ?: continue
            if (e.parent == destDir) continue
            if (e.isDir && isInside(destDir, e.path)) continue
            val target = reservePath(destDir, e.name)
            try { moveTree(e, target); n++ } finally { release(target) }
        }
        if (n > 0) changed()
        return n
    }

    /** Copies each path into [destDir] (the stored bytes are copied as they are, then checked). */
    fun copy(paths: List<String>, destDir: String, progress: (Int) -> Unit = {}, cancelled: () -> Boolean = { false }): Int {
        if (!isDir(destDir)) throw IOException("That folder is gone")
        var n = 0
        for (p in paths) {
            val e = entry(p) ?: continue
            if (e.isDir && isInside(destDir, e.path)) continue
            val target = reservePath(destDir, e.name)
            try {
                if (!e.isDir) copyFile(e, target, progress, cancelled) else {
                    writeDirRecord(target)
                    for (x in descendants(e.path).sortedBy { it.path.length }) {
                        val np = target + x.path.substring(e.path.length)
                        if (x.isDir) { if (x.blob != null) writeDirRecord(np) } else copyFile(x, np, progress, cancelled)
                    }
                }
                n++
            } finally {
                release(target)
            }
        }
        if (n > 0) changed()
        return n
    }

    private fun copyFile(e: Entry, newPath: String, progress: (Int) -> Unit, cancelled: () -> Boolean) {
        val src = e.blob ?: return
        val free = store.freeSpace()
        if (free >= 0 && free < e.blobLength + SPACE_MARGIN) throw NoSpaceException("Not enough free space to copy ${e.name}")
        val blob = newBlobName()
        var created = false
        try {
            val srcCrc = CRC32()
            store.openRead(src).use { f ->
                store.create(blob).use { out ->
                    created = true
                    out.write(BlobHeader(false, salt, e.iv!!, newPath, e.modified).bytes(keys.enc))
                    val buf = ByteArray(BUF)
                    var pos = BlobHeader.SIZE.toLong()
                    while (pos < f.length) {
                        if (cancelled()) throw CancelledException()
                        val n = f.read(pos, buf, 0, buf.size)
                        if (n <= 0) throw IOException("${e.name} is shorter than it should be")
                        srcCrc.update(buf, 0, n)
                        out.write(buf, 0, n)
                        pos += n
                        progress(n)
                    }
                    out.sync()
                }
            }
            val dst = CRC32()
            store.openRead(blob).use { f ->
                val buf = ByteArray(BUF)
                var pos = BlobHeader.SIZE.toLong()
                while (pos < f.length) {
                    val n = f.read(pos, buf, 0, buf.size)
                    if (n <= 0) break
                    dst.update(buf, 0, n)
                    pos += n
                }
            }
            if (dst.value != srcCrc.value) throw IOException("The copy of ${e.name} did not match")
            put(Entry(blob, false, newPath, e.size, e.modified, e.blobLength, -1, e.iv))
        } catch (t: Throwable) {
            if (created) runCatching { store.delete(blob) }
            throw t
        }
    }

    /** Deletes each path (folders with everything inside). Returns how many stored files were removed. */
    fun delete(paths: List<String>): Int {
        var n = 0
        for (p in paths) {
            val e = entry(p) ?: continue
            val all = if (e.isDir) descendants(e.path) + e else listOf(e)
            for (x in all) {
                val blob = x.blob ?: continue
                if (store.delete(blob)) n++
                synchronized(lock) { byPath.remove(x.path) }
            }
            synchronized(lock) { rebuildLocked() }
        }
        if (n > 0) changed()
        return n
    }

    /** Forgets [e] after it was moved out and the copy was checked. */
    fun removeAfterExport(e: Entry): Boolean {
        val blob = e.blob ?: return false
        val ok = store.delete(blob)
        if (ok) { put0Remove(e.path); changed() }
        return ok
    }

    private fun put0Remove(path: String) = synchronized(lock) { byPath.remove(path); rebuildLocked() }
}

fun bytesToHex(b: ByteArray): String = b.joinToString("") { "%02x".format(it) }
fun hexToBytes(s: String): ByteArray = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
