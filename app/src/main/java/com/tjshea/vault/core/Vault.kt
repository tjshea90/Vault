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
    /** True when the whole content is scrambled (v2); false for a file stored by 1.0.3 (v1). */
    val full: Boolean = false,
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
        /** Megabytes a second this device scrambles (whole-content AES-CTR), measured on 8 MB. */
        fun scrambleSpeed(): Double {
            val buf = ByteArray(BUF)
            val scr = Scrambler(Rand.bytes(32), Rand.bytes(16), Long.MAX_VALUE, full = true)
            scr.apply(0, buf, 0, buf.size) // warm up
            val total = 8L * 1024 * 1024
            val t0 = System.nanoTime()
            var pos = 0L
            while (pos < total) { scr.apply(pos, buf, 0, buf.size); pos += buf.size }
            val s = (System.nanoTime() - t0) / 1e9
            return if (s <= 0) 0.0 else total / 1048576.0 / s
        }
        private const val SPACE_MARGIN = 16L * 1024 * 1024
        /** Unfinished files older than this are left from a copy that was cut off, and are removed. */
        private const val TEMP_AGE_MS = 60 * 60 * 1000L
        /** Where a file goes when its name could not be read back (its header was damaged). */
        const val RECOVERED = "Recovered files"

        /** A new vault in an empty (or non-vault) folder. Returns it and its recovery code's keys. */
        fun create(store: BlobStore, typed: String): Vault {
            val code = RecoveryCode.normalize(typed) ?: throw IOException("Bad recovery code")
            if (KeyFile.parseOrNull(store.readKeyFile()) != null || findSalt(store) != null) throw IOException("This folder already holds a vault")
            val (kf, keys) = KeyFile.create(code)
            store.writeKeyFile(kf.bytes())
            return Vault(store, keys, kf.salt).also { it.load(null) }
        }

        /**
         * Opens with the recovery code. When the key file is lost or damaged (an empty or cut-off file),
         * it is rebuilt from the stored files themselves: each one carries the vault's salt.
         */
        fun openWithCode(store: BlobStore, typed: String, cache: ByteArray? = null): Vault {
            val code = RecoveryCode.normalize(typed) ?: throw WrongCodeException()
            val kf = KeyFile.parseOrNull(store.readKeyFile())
            if (kf != null) {
                val keys = kf.unlock(code) ?: throw WrongCodeException()
                return Vault(store, keys, kf.salt).also { it.load(cache) }
            }
            // No usable key file: take the salt from a stored file and prove the code on it.
            val salt = findSalt(store) ?: throw NoVaultException()
            val keys = VaultKeys.derive(code, salt)
            if (!opensAFile(store, keys, salt)) throw WrongCodeException()
            store.writeKeyFile(KeyFile(VaultKeys.ITERATIONS, salt, keys.verifier).bytes())
            return Vault(store, keys, salt).also { it.load(cache) }
        }

        /**
         * Opens with keys the app kept (behind the PIN). Refuses a folder that holds another vault.
         * A lost or damaged key file is rebuilt when the keys open the stored files.
         */
        fun openWithKeys(store: BlobStore, keys: VaultKeys, cache: ByteArray? = null): Vault {
            val kf = KeyFile.parseOrNull(store.readKeyFile())
            if (kf != null) {
                if (!keys.matches(kf.verifier)) throw WrongCodeException()
                return Vault(store, keys, kf.salt).also { it.load(cache) }
            }
            val salt = findSalt(store) ?: throw NoVaultException()
            if (!opensAFile(store, keys, salt)) throw WrongCodeException()
            store.writeKeyFile(KeyFile(VaultKeys.ITERATIONS, salt, keys.verifier).bytes())
            return Vault(store, keys, salt).also { it.load(cache) }
        }

        private fun headers(store: BlobStore): Sequence<ByteArray> = sequence {
            val header = ByteArray(BlobHeader.SIZE)
            for (b in runCatching { store.list() }.getOrDefault(emptyList())) {
                if (b.length < BlobHeader.SIZE) continue
                val ok = runCatching { store.openRead(b.name).use { readFully(it, 0, header) } }.getOrDefault(false)
                if (ok && BlobHeader.looksLike(header)) yield(header)
            }
        }

        /** The salt of the first vault file in [store], or null when it holds none. */
        private fun findSalt(store: BlobStore): ByteArray? = headers(store).firstNotNullOfOrNull { BlobHeader.peek(it)?.salt }

        /** True when [keys] open a file of the vault with [salt] (several are tried, in case one is damaged). */
        private fun opensAFile(store: BlobStore, keys: VaultKeys, salt: ByteArray): Boolean {
            var tried = 0
            for (h in headers(store)) {
                if (!h.copyOfRange(12, 28).contentEquals(salt)) continue
                if (runCatching { BlobHeader.parse(h, keys.enc) }.isSuccess) return true
                if (++tried >= 20) break
            }
            return false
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

    /** Guards the index (short holds only). */
    private val lock = Any()
    /** Taken by every change to stored files that others may also change: never while holding [lock]. */
    private val opLock = Any()
    /** Files 1.0.3 stored twice by an upgrade cut off at its last step (see [upgradeOne]). */
    private val leftovers = ArrayList<Entry>()
    /** Files the upgrade could not re-store this time (no space, or a read error). */
    private val skipped = HashSet<String>()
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

    /**
     * Builds the index; [cache] is a previous [cacheBytes] (it only saves reading headers).
     * Also repairs what an interruption can leave: unfinished copies are removed, a file whose name was
     * lost (its header cut off mid-rename) gets it back from [cache], or goes to [RECOVERED].
     */
    fun load(cache: ByteArray?) {
        runCatching { store.prepare() }
        val cached = HashMap<String, Entry>()
        if (cache != null) runCatching { parseCache(String(Gcm.openPacked(keys.enc, cache), Charsets.UTF_8), cached) }
        val fresh = HashMap<String, Entry>()
        val dupes = ArrayList<Entry>()
        val repairs = ArrayList<Entry>()
        var bad = 0
        val header = ByteArray(BlobHeader.SIZE)
        for (b in store.list()) {
            val c = cached[b.name]
            val e = if (c != null && c.blobLength == b.length && c.blobModified == b.lastModified) c else {
                if (b.length < BlobHeader.SIZE) { bad++; continue }
                val read = runCatching { store.openRead(b.name).use { f -> readFully(f, 0, header) } }.getOrDefault(false)
                val h = if (read) runCatching { BlobHeader.parse(header, keys.enc) }.getOrNull() else null
                if (h != null) {
                    Entry(b.name, h.isDir, h.path, if (h.isDir) 0 else b.length - BlobHeader.SIZE, h.modified, b.length, b.lastModified, h.iv, h.full)
                } else {
                    val peek = if (read) BlobHeader.peek(header) else null
                    if (peek == null || peek.isDir || !peek.salt.contentEquals(salt)) { bad++; continue }
                    // Ours, but the name part is damaged: the content is intact, so keep it.
                    val path = c?.path ?: childPath(RECOVERED, b.name)
                    Entry(b.name, false, path, b.length - BlobHeader.SIZE, c?.modified ?: b.lastModified, b.length, b.lastModified, peek.iv, peek.full)
                        .also { repairs.add(it) }
                }
            }
            var e2 = e
            val key = e.path
            val existing = fresh[key]
            if (existing != null) {
                // A folder record twice: keep one. A real name clash: show both.
                if (existing.isDir && e.isDir) { continue }
                if (!existing.isDir && !e.isDir && existing.full != e.full && existing.size == e.size && existing.modified == e.modified) {
                    // An upgrade cut off before it removed the old copy: show the new one, check the old later.
                    if (e.full) { fresh[key] = e; dupes.add(existing) } else dupes.add(e)
                    continue
                }
                var n = 2
                var p: String
                do { p = numbered(key, n++) } while (fresh.containsKey(p))
                e2 = Entry(e.blob, e.isDir, p, e.size, e.modified, e.blobLength, e.blobModified, e.iv, e.full)
            }
            fresh[e2.path] = e2
        }
        val now = System.currentTimeMillis()
        for (t in runCatching { store.temps() }.getOrDefault(emptyList())) {
            if (now - t.lastModified > TEMP_AGE_MS) runCatching { store.delete(t.name) }
        }
        synchronized(lock) {
            byPath = fresh
            unreadable = bad
            leftovers.clear()
            leftovers.addAll(dupes)
            rebuildLocked()
        }
        for (r in repairs) {
            val now2 = synchronized(lock) { byPath.values.firstOrNull { it.blob == r.blob } } ?: continue
            runCatching { synchronized(opLock) { put(repoint(now2, now2.path)) } }
        }
    }

    private fun parseCache(text: String, into: HashMap<String, Entry>) {
        for (line in text.lineSequence()) {
            val p = line.split('\t')
            if (p.size < 7) continue
            val iv = if (p[5].isEmpty()) null else hexToBytes(p[5])
            val isDir = p[3] == "1"
            val len = p[1].toLong()
            val full = p.size > 7 && p[7] == "1"
            into[p[0]] = Entry(p[0], isDir, p[6], if (isDir) 0 else len - BlobHeader.SIZE, p[4].toLong(), len, p[2].toLong(), iv, full)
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
                    .append(e.iv?.let { bytesToHex(it) } ?: "").append('\t').append(e.path).append('\t')
                    .append(if (e.full) '1' else '0').append('\n')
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
        val result = synchronized(opLock) {
            // Moved or renamed meanwhile: the new content goes where the file is now.
            val cur = synchronized(lock) { byPath.values.firstOrNull { it.blob == old.blob } }
            var now = e
            if (cur != null && cur.path != e.path) now = runCatching { repoint(e, cur.path) }.getOrDefault(e)
            if (cur != null) synchronized(lock) { byPath.remove(cur.path) }
            old.blob?.let { runCatching { store.delete(it) } }
            put(now)
            now
        }
        changed()
        return result
    }

    private fun writeBlob(
        path: String, input: InputStream, expectedSize: Long, modified: Long,
        progress: (Int) -> Unit, cancelled: () -> Boolean,
    ): Entry {
        val name = path.substringAfterLast('/')
        val blob = newBlobName()
        val tmp = BlobStore.TEMP_PREFIX + blob
        var created = false
        try {
            val iv = Rand.bytes(16)
            val scr = Scrambler(keys.enc, iv, Long.MAX_VALUE, full = true)
            val crc = CRC32()
            var total = 0L
            store.create(tmp).use { out ->
                created = true
                out.write(BlobHeader(false, salt, iv, path, modified, full = true).bytes(keys.enc))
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
            val check = checkContent(tmp, iv, total, true)
            if (check != crc.value) throw IOException("The stored copy of $name did not match; the original was kept")
            finish(tmp, blob, name)
            return Entry(blob, false, path, total, modified, total + BlobHeader.SIZE, -1, iv, true)
        } catch (t: Throwable) {
            if (created) runCatching { store.delete(tmp) }
            throw t
        }
    }

    /**
     * Gives a written and checked file its real name. Until then it has a [BlobStore.TEMP_PREFIX] name,
     * which the index never shows, so a copy cut off by a crash or a power loss never looks like a file.
     */
    private fun finish(tmp: String, blob: String, what: String) {
        if (!store.rename(tmp, blob)) throw IOException("Could not finish storing $what; the original was kept")
    }

    /** CRC32 of the real content of a stored file, read back from the disk. Throws if it is short. */
    private fun checkContent(blob: String, iv: ByteArray, size: Long, full: Boolean): Long {
        val crc = CRC32()
        store.openRead(blob).use { f ->
            if (f.length != size + BlobHeader.SIZE) throw IOException("The stored copy has the wrong size")
            ContentReader(f, Scrambler(keys.enc, iv, size, full), size).let { r ->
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
        return ContentReader(f, Scrambler(keys.enc, iv, e.size, e.full), e.size)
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
    fun contentCrc(e: Entry): Long = checkContent(e.blob ?: throw IOException("Not a file"), e.iv!!, e.size, e.full)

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
        val tmp = BlobStore.TEMP_PREFIX + blob
        val now = System.currentTimeMillis()
        try {
            store.create(tmp).use { out ->
                out.write(BlobHeader(true, salt, Rand.bytes(16), path, now).bytes(keys.enc))
                out.sync()
            }
            finish(tmp, blob, path.substringAfterLast('/'))
        } catch (t: Throwable) {
            runCatching { store.delete(tmp) }
            throw t
        }
        val e = Entry(blob, true, path, 0, now, BlobHeader.SIZE.toLong(), -1, null, true)
        put(e)
        return e
    }

    /**
     * Points a stored file at a new path by rewriting only the sealed name part of its header
     * (bytes 44 on). The kind, the IV and the content are never touched, so a write cut off by a power
     * loss loses at most the name, and [load] still finds the file.
     */
    private fun repoint(e: Entry, newPath: String): Entry {
        val blob = e.blob ?: return Entry(null, true, newPath, 0, e.modified, 0, 0, null)
        writeName(blob, e.isDir, e.iv, newPath, e.modified, e.full)
        return Entry(blob, e.isDir, newPath, e.size, e.modified, e.blobLength, -1, e.iv, e.full)
    }

    private fun writeName(blob: String, isDir: Boolean, iv: ByteArray?, path: String, modified: Long, full: Boolean) {
        store.openReadWrite(blob).use { f ->
            val h = BlobHeader(isDir, salt, iv ?: readIv(f), path, modified, full).bytes(keys.enc)
            f.write(BlobHeader.AAD_END.toLong(), h, BlobHeader.AAD_END, BlobHeader.SIZE - BlobHeader.AAD_END)
            f.sync()
        }
    }

    /** A folder record's IV is not kept in the index: read it, so the first 44 bytes stay as they are. */
    private fun readIv(f: RandomFile): ByteArray {
        val b = ByteArray(BlobHeader.AAD_END)
        if (!readFully(f, 0, b)) throw IOException("A stored file is damaged")
        return b.copyOfRange(28, 44)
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

    private fun moveTree(e0: Entry, target: String) = synchronized(opLock) {
        val e = entry(e0.path) ?: throw IOException("It is gone")
        val all = if (e.isDir) descendants(e.path) + e else listOf(e)
        val moved = ArrayList<Pair<String, Entry>>()
        try {
            for (x in all) {
                val np = target + x.path.substring(e.path.length)
                if (x.blob != null) moved.add(x.path to repoint(x, np))
                else moved.add(x.path to x) // implicit folder: follows its files
            }
        } finally {
            // Whatever was rewritten before an error is where its header now says.
            synchronized(lock) {
                for ((old, ne) in moved) {
                    byPath.remove(old)
                    if (ne.blob != null) byPath[ne.path] = ne
                }
                rebuildLocked()
            }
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
        val tmp = BlobStore.TEMP_PREFIX + blob
        var created = false
        try {
            val srcCrc = CRC32()
            store.openRead(src).use { f ->
                store.create(tmp).use { out ->
                    created = true
                    out.write(BlobHeader(false, salt, e.iv!!, newPath, e.modified, e.full).bytes(keys.enc))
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
            store.openRead(tmp).use { f ->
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
            finish(tmp, blob, e.name)
            put(Entry(blob, false, newPath, e.size, e.modified, e.blobLength, -1, e.iv, e.full))
        } catch (t: Throwable) {
            if (created) runCatching { store.delete(tmp) }
            throw t
        }
    }

    /** Deletes each path (folders with everything inside). Returns how many stored files were removed. */
    fun delete(paths: List<String>): Int {
        var n = 0
        for (p in paths) synchronized(opLock) {
            val e = entry(p) ?: return@synchronized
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
        val ok = synchronized(opLock) {
            val cur = synchronized(lock) { byPath.values.firstOrNull { it.blob == blob } }
            store.delete(blob).also { if (it && cur != null) put0Remove(cur.path) }
        }
        if (ok) changed()
        return ok
    }

    private fun put0Remove(path: String) = synchronized(lock) { byPath.remove(path); rebuildLocked() }

    // ---------------------------------------------------------------- upkeep (runs in the background)


    enum class Upkeep { DID_ONE, NOTHING_LEFT, STOPPED }

    /** Files stored by 1.0.3, whose content is only partly scrambled, still waiting for [upgradeOne]. */
    fun partlyScrambled(): List<Entry> = synchronized(lock) { byPath.values.filter { !it.isDir && it.blob != null && !it.full } }

    /** Of [partlyScrambled], those the last tries could not do (no free space for a second copy, or a read error). */
    fun upgradeSkipped(): Int = synchronized(lock) { skipped.size }

    /**
     * Re-stores one 1.0.3 file with its whole content scrambled: a new copy is written under a temporary
     * name, read back and checked, given its real name, and only then is the old copy removed. Stops
     * (and removes the unfinished copy) as soon as [stop] says so. A crash at any point leaves the file
     * whole: either the old copy, or both (then [load] shows one and the next call removes the other).
     */
    fun upgradeOne(stop: () -> Boolean = { false }): Upkeep {
        val left = synchronized(lock) { if (leftovers.isEmpty()) null else leftovers.removeAt(0) }
        if (left != null) { settleLeftover(left); return Upkeep.DID_ONE }
        val e = synchronized(lock) { byPath.values.firstOrNull { !it.isDir && it.blob != null && !it.full && it.blob !in skipped } }
            ?: return Upkeep.NOTHING_LEFT
        val oldBlob = e.blob!!
        val free = store.freeSpace()
        if (free >= 0 && free < e.blobLength + SPACE_MARGIN) { synchronized(lock) { skipped.add(oldBlob) }; return Upkeep.DID_ONE }
        val iv = Rand.bytes(16)
        val blob = newBlobName()
        val tmp = BlobStore.TEMP_PREFIX + blob
        var created = false
        try {
            val crc = CRC32()
            reader(e).use { r ->
                store.create(tmp).use { out ->
                    created = true
                    out.write(BlobHeader(false, salt, iv, e.path, e.modified, full = true).bytes(keys.enc))
                    val scr = Scrambler(keys.enc, iv, Long.MAX_VALUE, full = true)
                    val buf = ByteArray(BUF)
                    var pos = 0L
                    while (pos < e.size) {
                        if (stop()) throw CancelledException()
                        val n = r.read(pos, buf, 0, buf.size)
                        if (n <= 0) throw IOException("${e.name} is shorter than it should be")
                        crc.update(buf, 0, n)
                        scr.apply(pos, buf, 0, n)
                        out.write(buf, 0, n)
                        pos += n
                    }
                    out.sync()
                }
            }
            if (stop()) throw CancelledException()
            if (checkContent(tmp, iv, e.size, true) != crc.value) throw IOException("The new copy of ${e.name} did not match")
            synchronized(opLock) {
                val cur = synchronized(lock) { byPath.values.firstOrNull { it.blob == oldBlob } }
                if (cur == null) { runCatching { store.delete(tmp) }; created = false; return Upkeep.DID_ONE } // deleted or replaced meanwhile
                if (cur.path != e.path || cur.modified != e.modified) writeName(tmp, false, iv, cur.path, cur.modified, true)
                finish(tmp, blob, e.name)
                created = false
                val ne = Entry(blob, false, cur.path, cur.size, cur.modified, cur.size + BlobHeader.SIZE, -1, iv, true)
                synchronized(lock) { byPath[cur.path] = ne; rebuildLocked() }
                // If this delete fails, the next load sees the same file twice and settles it.
                runCatching { store.delete(oldBlob) }
            }
            changed()
            return Upkeep.DID_ONE
        } catch (c: CancelledException) {
            if (created) runCatching { store.delete(tmp) }
            return Upkeep.STOPPED
        } catch (t: Throwable) {
            if (created) runCatching { store.delete(tmp) }
            synchronized(lock) { skipped.add(oldBlob) }
            return Upkeep.DID_ONE
        }
    }

    /** An old copy left beside its upgraded one: removed when the two hold the same bytes, else shown too. */
    private fun settleLeftover(old: Entry) = synchronized(opLock) {
        val kept = entry(old.path)
        val same = kept != null && kept.blob != old.blob && kept.size == old.size &&
            runCatching { contentCrc(kept) == contentCrc(old) }.getOrDefault(false)
        if (same) {
            runCatching { store.delete(old.blob!!) }
        } else {
            val p = synchronized(lock) {
                var n = 2
                var q: String
                do { q = numbered(old.path, n++) } while (byPath.containsKey(q) || implicitDirs.containsKey(q))
                q
            }
            put(Entry(old.blob, false, p, old.size, old.modified, old.blobLength, old.blobModified, old.iv, old.full))
            changed()
        }
    }

    /** Files 1.0.3 kept in the vault folder itself, not yet moved into its hidden data folder. */
    fun unmoved(): List<String> = runCatching { store.legacy() }.getOrDefault(emptyList())

    /** Moves [names] (from [unmoved]) into the hidden data folder; returns how many moved. Names stay the same. */
    fun tidy(names: List<String>, stop: () -> Boolean = { false }): Int {
        var n = 0
        for (name in names) {
            if (stop()) break
            val ok = synchronized(opLock) { runCatching { store.relocate(name) }.getOrDefault(false) }
            if (!ok) break // this storage cannot move files: they stay where they are, which also works
            n++
        }
        return n
    }
}

fun bytesToHex(b: ByteArray): String = b.joinToString("") { "%02x".format(it) }
fun hexToBytes(s: String): ByteArray = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
