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
/** A file moved in whose start or end did not read back as it was before the move. */
class CheckFailedException(msg: String) : IOException(msg)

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
    /**
     * The stored format: 3 (light, footer at the end, 1.1.0+), 2 (whole content AES, 1.0.4), 1 (first 64 KB, 1.0.3), or
     * 4 (1.3.0: in an encrypted folder, BoxFile; [iv] is then its stream header). Code that knows only some of them must
     * say so, never take "not 3" for "old".
     */
    val fmt: Int = 3,
    /** The encrypted folder it is in (its own files and sub-folders only), or that it is ([isBox]). */
    val box: Box? = null,
) {
    /** Where the content starts in the stored file: right at the start for v3, after the header for v1 and v2. */
    val offset: Long get() = if (fmt == 3) 0L else if (fmt == 1 || fmt == 2) BlobHeader.SIZE.toLong() else throw IllegalStateException("format $fmt")
    /** True for an encrypted folder itself. */
    val isBox: Boolean get() = box != null && blob == null
    /** The same stored file under another path. */
    fun at(path: String) = Entry(blob, isDir, path, size, modified, blobLength, blobModified, iv, fmt, box)
    val name: String get() = path.substringAfterLast('/')
    val parent: String get() = parentOf(path)
    val lowerName: String by lazy { name.lowercase(Locale.ROOT) }
}

fun parentOf(path: String): String = if ('/' in path) path.substringBeforeLast('/') else ""
fun childPath(dir: String, name: String): String = if (dir.isEmpty()) name else "$dir/$name"
fun isInside(path: String, dir: String): Boolean = dir.isEmpty() || path == dir || path.startsWith("$dir/")

/** Reads a file's real content at any position. */
abstract class ContentReader(val size: Long) : AutoCloseable {
    abstract fun read(pos: Long, buf: ByteArray, off: Int, len: Int): Int
    /** False once it reads nothing any more, because its encrypted folder was locked. */
    open val usable: Boolean get() = true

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
}

/** Formats 1 to 3: unscrambles on the fly. */
class LightReader(private val file: RandomFile, private val scrambler: ContentScrambler, size: Long, private val offset: Long) : ContentReader(size) {
    override fun read(pos: Long, buf: ByteArray, off: Int, len: Int): Int {
        if (pos >= size) return -1
        val want = minOf(len.toLong(), size - pos).toInt()
        var done = 0
        while (done < want) {
            val n = file.read(offset + pos + done, buf, off + done, want - done)
            if (n <= 0) break
            done += n
        }
        if (done <= 0) return -1
        scrambler.apply(pos, buf, off, done)
        return done
    }

    override fun close() = file.close()
}

/**
 * The vault: an index of every stored file (built from the headers, cached), and every operation on it.
 * Plain Kotlin, no Android, so the whole of it, recovery included, is tested on the JVM.
 * Copying runs outside the index lock, so the screen never waits behind a long import.
 */
class Vault private constructor(val store: BlobStore, val keys: VaultKeys, internal val salt: ByteArray) {

    companion object {
        internal const val BUF = 128 * 1024
        private val OP_LOCK = Any()
        /** Ids of moves under way in this app (whatever Vault object runs them): left alone by [finishPendingMoves]. */
        private val inFlight = HashSet<String>()
        /** Megabytes a second this device unscrambles the scrambled parts of a file (format v3), measured on 8 MB. */
        fun scrambleSpeed(): Double {
            val buf = ByteArray(BUF)
            val scr = LightScrambler.of(Rand.bytes(32), Rand.bytes(16), Long.MAX_VALUE / 2)
            scr.apply(0, buf, 0, buf.size) // warm up
            val total = 8L * 1024 * 1024
            val t0 = System.nanoTime()
            var pos = 0L
            while (pos < total) { scr.apply(pos % BlobFooter.HEAD, buf, 0, buf.size); pos += buf.size }
            val s = (System.nanoTime() - t0) / 1e9
            return if (s <= 0) 0.0 else total / 1048576.0 / s
        }
        internal const val SPACE_MARGIN = 16L * 1024 * 1024
        /** A move note with no moving file and no stored file is kept this long (a listing can miss a file). */
        private const val NOTE_AGE_MS = 30L * 24 * 3600 * 1000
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
            // a key file that parses but is damaged (iterations, salt, verifier) no longer stops here.
            val keys = kf?.takeIf { it.iterations in 1_000..10_000_000 }?.unlock(code)
            if (kf != null && keys != null) return Vault(store, keys, kf.salt).also { it.load(cache) }
            // No usable key file (lost, cut off, or no longer matching): the stored files carry the salt.
            val (salt, k) = saltThatOpens(store) { VaultKeys.derive(code, it) }
                ?: throw if (kf != null || findSalt(store) != null) WrongCodeException() else NoVaultException()
            store.writeKeyFile(KeyFile(VaultKeys.ITERATIONS, salt, k.verifier).bytes())
            return Vault(store, k, salt).also { it.load(cache) }
        }

        /**
         * Opens with keys the app kept (behind the PIN). Refuses a folder that holds another vault.
         * A lost or damaged key file is rebuilt when the keys open the stored files.
         */
        fun openWithKeys(store: BlobStore, keys: VaultKeys, cache: ByteArray? = null): Vault {
            val kf = KeyFile.parseOrNull(store.readKeyFile())
            if (kf != null && keys.matches(kf.verifier)) {
                // the verifier does not cover the salt; trust the key file's salt only when a stored
                // file carries it (or there are none yet), else take the salt of the files these keys open.
                if (saltInFiles(store, kf.salt)) return Vault(store, keys, kf.salt).also { it.load(cache) }
                saltThatOpens(store) { keys }?.let { (salt, _) ->
                    store.writeKeyFile(KeyFile(VaultKeys.ITERATIONS, salt, keys.verifier).bytes())
                    return Vault(store, keys, salt).also { it.load(cache) }
                }
                return Vault(store, keys, kf.salt).also { it.load(cache) }
            }
            val (salt, _) = saltThatOpens(store) { keys }
                ?: throw if (kf != null || findSalt(store) != null) WrongCodeException() else NoVaultException()
            store.writeKeyFile(KeyFile(VaultKeys.ITERATIONS, salt, keys.verifier).bytes())
            return Vault(store, keys, salt).also { it.load(cache) }
        }

        /** True when a stored file carries [salt], or when there are no stored files yet. */
        private fun saltInFiles(store: BlobStore, salt: ByteArray): Boolean {
            var any = false
            for (st in stamps(store)) {
                val s = saltOf(st) ?: continue
                any = true
                if (s.contentEquals(salt)) return true
            }
            return !any
        }

        /** The salt (and keys) of the stored files that [keysFor] opens: each distinct salt is tried, a few at most. */
        private fun saltThatOpens(store: BlobStore, keysFor: (ByteArray) -> VaultKeys): Pair<ByteArray, VaultKeys>? {
            val tried = ArrayList<ByteArray>()
            for (st in stamps(store)) {
                val s = saltOf(st) ?: continue
                if (tried.any { it.contentEquals(s) }) continue
                tried.add(s)
                val k = keysFor(s)
                if (opensAFile(store, k, s)) return s to k
                if (tried.size >= 8) break
            }
            return null
        }

        /** What the start or the end of a stored file says without any key: which kind it is, and its bytes. */
        private enum class Mark { FOOTER, HEADER, BOX_FILE, BOX_RECORD }
        private class Stamp(val mark: Mark, val bytes: ByteArray)

        /** The header (v1, v2, folders), the footer (v3), or a box's first block of each stored file. */
        private fun stamps(store: BlobStore): Sequence<Stamp> = sequence {
            for (b in runCatching { store.list() }.getOrDefault(emptyList())) {
                if (b.length < BlobHeader.SIZE) continue
                val tail = ByteArray(BlobFooter.SIZE)
                val head = ByteArray(BlobHeader.SIZE)
                val got = runCatching {
                    store.openRead(b.name).use { f ->
                        if (readFully(f, b.length - BlobFooter.SIZE, tail) && BlobFooter.looksLike(tail)) Stamp(Mark.FOOTER, tail)
                        else if (!readFully(f, 0, head)) null
                        else if (BlobHeader.looksLike(head)) Stamp(Mark.HEADER, head)
                        else if (BoxFile.looksLike(head) || BoxRecord.looksLike(head)) {
                            val block = ByteArray(BoxFile.BLOCK)
                            if (readFully(f, 0, block)) Stamp(if (BoxFile.looksLike(head)) Mark.BOX_FILE else Mark.BOX_RECORD, block) else null
                        } else null
                    }
                }.getOrNull() ?: continue
                yield(got)
            }
        }

        private fun saltOf(s: Stamp): ByteArray? = when (s.mark) {
            Mark.FOOTER -> BlobFooter.peek(s.bytes)?.salt
            Mark.HEADER -> BlobHeader.peek(s.bytes)?.salt
            else -> s.bytes.copyOfRange(12, 28)
        }

        /** The salt of the first vault file in [store], or null when it holds none. */
        private fun findSalt(store: BlobStore): ByteArray? = stamps(store).firstNotNullOfOrNull { saltOf(it) }

        /** True when [keys] open a file of the vault with [salt] (several are tried, in case one is damaged). */
        private fun opensAFile(store: BlobStore, keys: VaultKeys, salt: ByteArray): Boolean {
            var tried = 0
            for (st in stamps(store)) {
                if (saltOf(st)?.contentEquals(salt) != true) continue
                val ok = when (st.mark) {
                    Mark.FOOTER -> runCatching { BlobFooter.parse(st.bytes, keys.enc) }.isSuccess
                    Mark.HEADER -> runCatching { BlobHeader.parse(st.bytes, keys.enc) }.isSuccess
                    Mark.BOX_FILE -> BoxFile.route(st.bytes, 0, BoxFile.routeKey(keys.enc), salt) != null
                    Mark.BOX_RECORD -> runCatching { BoxRecord.parse(st.bytes, keys.enc, salt) }.isSuccess
                }
                if (ok) return true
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

        /** What a save of the file [name] is called that can't take its place (see [saveBeside]). */
        fun besideName(name: String, unfinished: Boolean = true): String {
            val dot = name.lastIndexOf('.').takeIf { it > 0 } ?: name.length
            return name.substring(0, dot) + (if (unfinished) " (unfinished save)" else " (other save)") + name.substring(dot)
        }

        fun sanitizeName(raw: String): String {
            val cleaned = raw.map { c -> if (c == '/' || c == '\\' || c.code < 32 || c == '\u007f') '_' else c }.joinToString("").trim()
            // at most 200 characters and 240 UTF-8 bytes, never cutting a character (an emoji) in half.
            val sb = StringBuilder()
            var i = 0; var chars = 0; var bytes = 0
            while (i < cleaned.length && chars < 200) {
                val cp = cleaned.codePointAt(i)
                val n = when { cp < 0x80 -> 1; cp < 0x800 -> 2; cp < 0x10000 -> 3; else -> 4 }
                if (bytes + n > 240) break
                sb.appendCodePoint(cp); i += Character.charCount(cp); chars++; bytes += n
            }
            val s = sb.toString().trim()
            return when (s) {
                "", ".", ".." -> "unnamed"
                else -> s
            }
        }
    }

    /** Guards the index (short holds only). */
    internal val lock = Any()
    /**
     * Taken by every change to stored files that others may also change: never while holding [lock]. Shared by
     * every Vault object, so a vault opened again while a move of the last one still runs cannot touch it.
     */
    internal val opLock = OP_LOCK
    /** Files 1.0.3 stored twice by an upgrade cut off at its last step (see [upgradeOne]). */
    private val leftovers = ArrayList<Entry>()
    /** Files the upgrade could not re-store this time (no space, or a read error). */
    private val skipped = HashSet<String>()
    internal var byPath = HashMap<String, Entry>()
    private var kids: Map<String, List<Entry>> = emptyMap()
    private var implicitDirs: Map<String, Entry> = emptyMap()
    private var lowerTaken: Set<String> = emptySet()
    private val reserved = HashSet<String>()

    /** The encrypted folders (1.3.0). Everything else in this class is about files stored the normal way. */
    val boxes = Boxes(this)

    /** Stored files this vault could not read (another vault's, or damaged). */
    @Volatile var unreadable = 0
        private set
    @Volatile var version = 0
        private set
    /** Called after every change, on the thread that made it. */
    @Volatile var onChange: (() -> Unit)? = null
    /**
     * Called when Vault itself stored a file anew (moved over the border of an encrypted folder, encrypted, decrypted, upgraded): with the
     * old entry and the new one, while both stored files are there. An address given to another app for the one then leads to the other.
     */
    @Volatile var onStoredAnew: ((Entry, Entry) -> Unit)? = null
    internal fun storedAnew(old: Entry, new: Entry) { if (!old.isDir) runCatching { onStoredAnew?.invoke(old, new) } }

    // ---------------------------------------------------------------- index

    /**
     * Builds the index; [cache] is a previous [cacheBytes] (it only saves reading headers).
     * Also repairs what an interruption can leave: a move-in cut off half-way is finished, unfinished copies are
     * removed, a file whose name was lost (its header cut off mid-rename) gets it back from [cache], or goes to
     * [RECOVERED].
     */
    fun load(cache: ByteArray?) {
        runCatching { store.prepare() }
        val cached = HashMap<String, Entry>()
        val cachedBoxed = HashMap<String, Pair<BlobInfo, String>>()
        if (cache != null) runCatching { parseCache(String(Gcm.openPacked(keys.enc, cache), Charsets.UTF_8), cached, cachedBoxed) }
        val boxScan = boxes.Scan(cachedBoxed)
        // Moves cut off by a crash or a power cut are finished first, so their files are listed below.
        runCatching { finishPendingMoves() }
        val fresh = HashMap<String, Entry>()
        val dupes = ArrayList<Entry>()
        val repairs = ArrayList<Entry>()
        val redo = ArrayList<String>()
        var bad = 0
        val header = ByteArray(BlobHeader.SIZE)
        val footer = ByteArray(BlobFooter.SIZE)
        for (b in store.list()) {
            val c = cached[b.name]
            val e = if (c != null && c.blobLength == b.length && c.blobModified == b.lastModified) c else {
                if (b.length < BlobHeader.SIZE) { bad++; continue }
                if (boxScan.known(b)) continue
                var tailRead = false
                var headRead = false
                runCatching {
                    store.openRead(b.name).use { f ->
                        tailRead = readFully(f, b.length - BlobFooter.SIZE, footer)
                        if (!(tailRead && BlobFooter.looksLike(footer))) headRead = readFully(f, 0, header)
                    }
                }
                val isV3 = tailRead && BlobFooter.looksLike(footer)
                if (isV3) {
                    val ft = runCatching { BlobFooter.parse(footer, keys.enc) }.getOrNull()
                    val peek = BlobFooter.peek(footer)
                    if (ft != null && ft.salt.contentEquals(salt) && b.length == ft.length + ft.backup + BlobFooter.SIZE) {
                        if (ft.state != 0) redo.add(b.name)
                        Entry(b.name, false, ft.path, ft.length, ft.modified, b.length, b.lastModified, ft.iv, 3)
                    } else if (peek != null && peek.salt.contentEquals(salt) && b.length == peek.length + peek.backup + BlobFooter.SIZE) {
                        // Ours, but the name part is damaged: the content is intact, so keep it.
                        if (peek.state != 0) redo.add(b.name)
                        val path = c?.path ?: childPath(RECOVERED, b.name)
                        Entry(b.name, false, path, peek.length, c?.modified ?: b.lastModified, b.length, b.lastModified, peek.iv, 3)
                            .also { repairs.add(it) }
                    } else { bad++; continue }
                } else {
                    if (headRead && boxScan.take(b, header)) continue
                    val h = if (headRead) runCatching { BlobHeader.parse(header, keys.enc) }.getOrNull() else null
                    if (h != null) {
                        Entry(b.name, h.isDir, h.path, if (h.isDir) 0 else b.length - BlobHeader.SIZE, h.modified, b.length, b.lastModified, h.iv, if (h.full) 2 else 1)
                    } else {
                        val peek = if (headRead) BlobHeader.peek(header) else null
                        if (peek == null || peek.isDir || !peek.salt.contentEquals(salt)) { if (!boxScan.damaged(b)) bad++; continue }
                        // Ours, but the name part is damaged: the content is intact, so keep it.
                        val path = c?.path ?: childPath(RECOVERED, b.name)
                        Entry(b.name, false, path, b.length - BlobHeader.SIZE, c?.modified ?: b.lastModified, b.length, b.lastModified, peek.iv, if (peek.full) 2 else 1)
                            .also { repairs.add(it) }
                    }
                }
            }
            var e2 = e
            val key = e.path
            val existing = fresh[key]
            if (existing != null) {
                // A folder record twice: keep one. A real name clash: show both.
                if (existing.isDir && e.isDir) { continue }
                if (!existing.isDir && !e.isDir && existing.fmt != e.fmt && existing.size == e.size && existing.modified == e.modified) {
                    // An upgrade cut off before it removed the old copy: show the newer format, check the old later.
                    if (e.fmt > existing.fmt) { fresh[key] = e; dupes.add(existing) } else dupes.add(e)
                    continue
                }
                // Of two files the later one has the plain name (a save that was cut off before the old version went).
                val later = !existing.isDir && !e.isDir && e.modified > existing.modified
                val x = if (later) existing else e
                if (later) fresh[key] = e
                var n = 2
                var p: String
                do { p = numbered(key, n++) } while (fresh.containsKey(p))
                e2 = Entry(x.blob, x.isDir, p, x.size, x.modified, x.blobLength, x.blobModified, x.iv, x.fmt)
            }
            fresh[e2.path] = e2
        }
        val now = System.currentTimeMillis()
        for (t in runCatching { store.temps() }.getOrDefault(emptyList())) {
            if (now - t.lastModified <= TEMP_AGE_MS) continue
            // A copy written and checked, but cut off before its last step (the rename): kept, never thrown away,
            // unless the same file is already there (an upgrade or copy whose old copy is still listed).
            // Could not be read now (an I/O error): left for a later open, never taken for an unfinished copy.
            // One of an encrypted folder waits until that is open.
            val kept = try { if (boxScan.temp(t)) continue; completeTemp(t) } catch (e: Exception) { continue }
            val same = kept != null && fresh[kept.path]?.let { it.size == kept.size && it.modified == kept.modified && it.fmt == 3 } == true
            if (kept == null || same) { runCatching { store.delete(t.name) }; continue }
            if (!store.rename(t.name, kept.blob!!)) continue
            val older = fresh[kept.path]
            if (older != null && !older.isDir && older.fmt != 3 && older.size == kept.size && older.modified == kept.modified) {
                fresh[kept.path] = kept; dupes.add(older); continue
            }
            var p = kept.path
            var k = 2
            while (fresh.containsKey(p)) p = numbered(kept.path, k++)
            fresh[p] = Entry(kept.blob, false, p, kept.size, kept.modified, kept.blobLength, kept.blobModified, kept.iv, 3)
        }
        // A finished file whose footer still says "being scrambled" (only by a write cut off at its last byte).
        for (name in redo) runCatching { synchronized(opLock) { store.openReadWrite(name).use { f -> settle(f) } } }
        // The encrypted folders, locked: what is under them is not in the index until they are opened.
        boxScan.settle(fresh, dupes)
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
        boxes.mend()
    }

    /** The entry a finished v3 copy left under its temporary name [t] would have, or null when it is not one. */
    private fun completeTemp(t: BlobInfo): Entry? {
        if (t.length < BlobFooter.SIZE) return null
        val b = ByteArray(BlobFooter.SIZE)
        store.openRead(t.name).use { f -> if (!readFully(f, t.length - BlobFooter.SIZE, b)) throw IOException("${t.name} is short") }
        val ft = runCatching { BlobFooter.parse(b, keys.enc) }.getOrNull() ?: return null
        if (!ft.salt.contentEquals(salt) || ft.state != 0 || t.length != ft.length + ft.backup + BlobFooter.SIZE) return null
        val blob = t.name.removePrefix(BlobStore.TEMP_PREFIX)
        if (!BlobStore.isStoredName(blob)) return null
        return Entry(blob, false, ft.path, ft.length, ft.modified, t.length, -1, ft.iv, 3)
    }

    private fun parseCache(text: String, into: HashMap<String, Entry>, boxed: HashMap<String, Pair<BlobInfo, String>>) {
        for (line in text.lineSequence()) {
            val p = line.split('\t')
            if (p[0] == Boxes.CACHE_MARK && p.size == 5) { boxed[p[1]] = BlobInfo(p[1], p[2].toLong(), p[3].toLong()) to p[4]; continue }
            if (p.size < 7) continue
            val iv = if (p[5].isEmpty()) null else hexToBytes(p[5])
            val isDir = p[3] == "1"
            val len = p[1].toLong()
            // Field 8 (1.1.0+) is the format; older caches had only field 7, 1 for v2.
            val fmt = if (p.size > 8) p[8].toInt() else if (p.size > 7 && p[7] == "1") 2 else 1
            val size = when {
                isDir -> 0
                fmt == 3 -> p[9].toLong()
                else -> len - BlobHeader.SIZE
            }
            into[p[0]] = Entry(p[0], isDir, p[6], size, p[4].toLong(), len, p[2].toLong(), iv, fmt)
        }
    }

    /**
     * The index, sealed with the vault key, for the app's private cache. Of an encrypted folder's files it only says that they
     * are such: their names are for whoever knows its password, never for whoever has the vault's key.
     */
    fun cacheBytes(): ByteArray {
        val sb = StringBuilder()
        synchronized(lock) {
            boxes.cacheLines(sb)
            for (e in byPath.values) {
                if (e.box != null) continue
                val blob = e.blob ?: continue
                sb.append(blob).append('\t').append(e.blobLength).append('\t').append(e.blobModified).append('\t')
                    .append(if (e.isDir) '1' else '0').append('\t').append(e.modified).append('\t')
                    .append(e.iv?.let { bytesToHex(it) } ?: "").append('\t').append(e.path).append('\t')
                    .append(if (e.fmt == 2) '1' else '0').append('\t').append(e.fmt).append('\t').append(e.size).append('\n')
            }
        }
        return Gcm.sealPacked(keys.enc, sb.toString().toByteArray(Charsets.UTF_8))
    }

    private var rebuiltAt = 0L

    /** With [lock] held: like [rebuildLocked], but not more than twice a second (for work on many files; it rebuilds once more at its end). */
    internal fun rebuildSoon() { if (System.nanoTime() - rebuiltAt > 500_000_000L) rebuildLocked() }

    internal fun rebuildLocked() {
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
        rebuiltAt = System.nanoTime()
        version++
    }

    internal fun changed() {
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

    /** [boxed]: also what is in encrypted folders that are open. */
    fun search(query: String, limit: Int = 1000, boxed: Boolean = true): List<Entry> {
        val q = query.trim().lowercase(Locale.ROOT)
        if (q.isEmpty()) return emptyList()
        val out = ArrayList<Entry>()
        synchronized(lock) {
            for (e in byPath.values) { if (e.lowerName.contains(q) && (boxed || e.box == null && boxes.over(e.path) == null)) { out.add(e); if (out.size >= limit) break } }
            for (e in implicitDirs.values) { if (out.size < limit && e.lowerName.contains(q) && (boxed || boxes.over(e.path) == null)) out.add(e) }
        }
        return out
    }

    /** Files and folders, those of encrypted folders left out (other apps are told this number). */
    fun count(): Int = synchronized(lock) { byPath.values.count { it.box == null } }

    fun totalBytes(): Long = synchronized(lock) { byPath.values.sumOf { it.size } }

    // ---------------------------------------------------------------- names

    internal fun numbered(path: String, n: Int): String {
        val dir = parentOf(path)
        val name = path.substringAfterLast('/')
        val dot = name.lastIndexOf('.')
        val nn = if (dot > 0) "${name.substring(0, dot)} ($n)${name.substring(dot)}" else "$name ($n)"
        return childPath(dir, nn)
    }

    /** A free path for [name] in [dir], reserved until [release]. */
    internal fun reservePath(dir: String, name: String, except: String? = null): String = synchronized(lock) {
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

    internal fun release(path: String) = synchronized(lock) { reserved.remove(path.lowercase(Locale.ROOT)) }

    internal fun newBlobName(): String = Rand.hex(10)

    private fun put(e: Entry) = synchronized(lock) { boxes.place(e); rebuildLocked() }

    // ---------------------------------------------------------------- import / export

    /**
     * Copies [input] into the vault as [name] in [dir], then reads the stored copy back and checks it
     * byte for byte (CRC32 and length) before returning. On any failure the stored copy is removed and
     * the error is thrown, so the caller deletes the original only after this returns. When it is meant for the
     * encrypted folder [into], it goes there or nowhere, also when that one was moved meanwhile.
     */
    fun importStream(
        dir: String, name: String, input: InputStream, expectedSize: Long, modified: Long,
        progress: (Int) -> Unit = {}, cancelled: () -> Boolean = { false }, into: Box? = null, blob: String = newBlobName(),
    ): Entry {
        val free = store.freeSpace()
        if (free >= 0 && expectedSize >= 0 && free < expectedSize + BlobFooter.SIZE + SPACE_MARGIN) {
            throw NoSpaceException("Not enough free space for $name")
        }
        val box = boxes.over(dir)
        boxes.checkStill(into, box)
        if (box != null) boxes.checkReady(box)
        val path = reservePath(dir, name)
        try {
            val e = if (box == null) writeBlob(path, input, expectedSize, modified, progress, cancelled, blob)
            else {
                val k = boxes.take(box)
                try { boxes.write(box, k, path, false, input, expectedSize, modified, BoxWork({}, progress, cancelled), blob) } finally { k.wipe() }
            }
            put(e)
            changed()
            return e
        } finally {
            release(path)
        }
    }

    /**
     * Replaces the content of the file at [path] (a stream from another app that knows no more than the path). The new copy
     * is written and checked first; only then is the old one removed.
     */
    fun overwrite(
        path: String, input: InputStream, expectedSize: Long, modified: Long,
        progress: (Int) -> Unit = {}, cancelled: () -> Boolean = { false },
    ): Entry {
        val old = entry(path) ?: throw IOException("It is gone")
        if (old.isDir) throw IOException("That is a folder")
        // Whoever saves by a path never sees an encrypted folder.
        if (boxes.over(path) != null) throw IOException("A file in an encrypted folder can't be replaced by its path")
        return replace(old, input, expectedSize, modified, progress, cancelled)
    }

    /**
     * What a save from another app belongs to: the stored file it was opened from ([blob]), where that was, and how it looked.
     * [box]: the encrypted folder it is in; a save meant for that never goes anywhere else. [next]: the name a new version was given before it
     * was stored; when there is a file of that name, that version got in, and it counts.
     */
    class Origin(val blob: String, val path: String, val size: Long, val modified: Long, val box: Box? = null, val next: String = "")

    /** While its new version was being written the file was stored anew somewhere else, or deleted: to be looked up again. */
    class ElsewhereException : IOException("The file was moved or deleted meanwhile")

    /**
     * The file [o] stands for, wherever it is now. When its stored file is gone, the one at its old path counts only if it is the
     * very same content stored anew (by the upkeep, or because its folder was encrypted): never another file that got its name.
     */
    fun find(o: Origin): Entry? = synchronized(lock) {
        (if (o.next.isEmpty()) null else byPath.values.firstOrNull { it.blob == o.next && !it.isDir })
            ?: byPath.values.firstOrNull { it.blob == o.blob && !it.isDir }
            ?: byPath[o.path]?.takeIf { !it.isDir && it.blob != null && it.size == o.size && it.modified == o.modified }
    }

    /**
     * Stores what another app saved into the file [o], all [size] bytes of [input]: the new version is written, synced and
     * read back before the old one goes. A file that was deleted or moved out before comes back where it was. The new version is
     * stored under the name [blob]; [ready] is called when it is on the disk, just before it takes over (an error there keeps the old one, and
     * the new one goes). An [ElsewhereException] when the file went elsewhere in the meantime.
     */
    fun save(o: Origin, input: InputStream, size: Long, modified: Long, blob: String = newBlobName(), there: Boolean = false, ready: () -> Unit = {}): Entry {
        val old = find(o) ?: if (there) throw ElsewhereException() else return importStream(parentOf(o.path), o.path.substringAfterLast('/'), input, size, modified, into = o.box, blob = blob)
        return replace(old, input, size, modified, {}, { false }, blob, ready)
    }

    private fun replace(
        old: Entry, input: InputStream, size: Long, modified: Long, progress: (Int) -> Unit, cancelled: () -> Boolean,
        blob: String = newBlobName(), ready: (() -> Unit)? = null,
    ): Entry {
        // In an encrypted folder the new version is encrypted too, also when the old one was not yet.
        val box = old.box ?: boxes.over(old.path)?.takeIf { !it.turningOff }
        if (box == null) {
            needRoom(maxOf(0, size), old.name)
            return swapIn(old, storeSurely { writeBlob(old.path, input, size, modified, progress, cancelled, blob) }, null, ready)
        }
        val k = boxes.take(box)
        try {
            return swapIn(old, boxes.write(box, k, old.path, false, input, size, modified, BoxWork({}, progress, cancelled), blob), k, ready)
        } finally {
            k.wipe()
        }
    }

    /** The index shows [new] in the place of [old], in one step, and only then the stored file of [old] goes. */
    private fun swapIn(old: Entry, new: Entry, k: BoxKeys?, ready: (() -> Unit)?): Entry {
        fun drop(e: Entry) { if (e.box != null) boxes.drop(e.box, e.blob!!) else runCatching { store.delete(e.blob!!) } }
        val now = synchronized(opLock) {
            // Its encrypted folder was locked in this moment: nothing in it may be changed now. The old version stays.
            if (new.box?.isOpen == false) { drop(new); throw BoxLockedException() }
            // Moved or renamed meanwhile: the new content goes where the file is now. Deleted, moved out or stored anew
            // meanwhile: it is a file of its own, under a free name, or whoever asked looks where the file is now.
            val cur = synchronized(lock) { byPath.values.firstOrNull { it.blob == old.blob } }
            var free: String? = null
            try {
                if (cur == null && ready != null) throw ElsewhereException()
                val to = cur?.path ?: reservePath(new.parent, new.name).also { free = it }
                val e = if (to == new.path) new else if (new.box != null) boxes.setPath(new.box, k!!, new, to) else repoint(new, to)
                if (cur != null) ready?.invoke()
                synchronized(lock) {
                    if (cur != null) byPath.remove(cur.path)
                    boxes.place(e)
                    rebuildLocked()
                }
                if (cur != null) drop(cur)
                e
            } catch (t: Throwable) {
                if (synchronized(lock) { byPath.values.none { it.blob == new.blob } }) drop(new)
                throw t
            } finally {
                free?.let { release(it) }
            }
        }
        changed()
        return now
    }

    /**
     * A save that must not take the place of the file [o]: next to it. [unfinished]: what an app had written when it was cut off; else a
     * whole version, of a file that someone else saved meanwhile.
     */
    fun saveBeside(o: Origin, input: InputStream, size: Long, modified: Long, unfinished: Boolean = true, cancelled: () -> Boolean = { false }): Entry {
        val at = find(o)?.path ?: o.path
        return importStream(parentOf(at), besideName(at.substringAfterLast('/'), unfinished), input, size, modified, {}, cancelled, o.box)
    }

    internal fun writeBlob(
        path: String, input: InputStream, expectedSize: Long, modified: Long,
        progress: (Int) -> Unit, cancelled: () -> Boolean, blob: String = newBlobName(),
    ): Entry {
        val w = writeTemp(path, input, expectedSize, modified, progress, cancelled, blob)
        try {
            finish(w.tmp, w.blob, path.substringAfterLast('/'))
        } catch (t: Throwable) {
            runCatching { store.delete(w.tmp) }
            throw t
        }
        return Entry(w.blob, false, path, w.size, modified, w.size + BlobFooter.SIZE, -1, w.iv, 3)
    }

    /** A stored file written and checked under its temporary name [tmp], waiting for [finish]. */
    private class Written(val tmp: String, val blob: String, val iv: ByteArray, val size: Long)

    /**
     * Writes [input] as a new v3 file under a temporary name: the content (its first [BlobFooter.HEAD] bytes
     * scrambled as they go), then the last part scrambled in place and the footer. Then reads it all back and
     * checks it (CRC32 and length). On any failure the temporary file is removed and the error thrown.
     */
    private fun writeTemp(
        path: String, input: InputStream, expectedSize: Long, modified: Long,
        progress: (Int) -> Unit, cancelled: () -> Boolean, blob: String = newBlobName(),
    ): Written {
        val name = path.substringAfterLast('/')
        val tmp = BlobStore.TEMP_PREFIX + blob
        var created = false
        try {
            val iv = Rand.bytes(16)
            val pad = LightScrambler.pad(keys.enc, iv)
            // Scrambles only the head while streaming (the length, and so the tail, is known only at the end).
            val head = LightScrambler(pad, Long.MAX_VALUE / 4)
            val crc = CRC32()
            var total = 0L
            store.create(tmp).use { out ->
                created = true
                val buf = ByteArray(BUF)
                while (true) {
                    if (cancelled()) throw CancelledException()
                    val n = input.read(buf)
                    if (n < 0) break
                    if (n == 0) continue
                    crc.update(buf, 0, n)
                    if (total < BlobFooter.HEAD) head.apply(total, buf, 0, n)
                    out.write(buf, 0, n)
                    total += n
                    progress(n)
                }
                out.sync()
            }
            if (expectedSize >= 0 && total != expectedSize) throw IOException("Only part of $name could be read")
            store.openReadWrite(tmp).use { f ->
                if (f.length != total) throw IOException("The stored copy of $name has the wrong size")
                val t = BlobFooter.tail(total)
                if (t > 0) {
                    val at = total - t
                    val tb = ByteArray(t.toInt())
                    if (!readFully(f, at, tb)) throw IOException("The stored copy of $name is short")
                    LightScrambler(pad, total).apply(at, tb, 0, tb.size)
                    f.write(at, tb, 0, tb.size)
                    f.sync() // the scrambled tail is on the disk before the footer that vouches for it
                }
                val ft = BlobFooter(salt, iv, total, 0, 0, path, modified).bytes(keys.enc)
                f.write(total, ft, 0, ft.size)
                f.sync()
            }
            val check = checkContent(tmp, iv, total, 3)
            if (check != crc.value) throw IOException("The stored copy of $name did not match; the original was kept")
            return Written(tmp, blob, iv, total)
        } catch (t: Throwable) {
            if (created) runCatching { store.delete(tmp) }
            throw t
        }
    }

    /**
     * Gives a written and checked file its real name. Until then it has a [BlobStore.TEMP_PREFIX] name,
     * which the index never shows, so a copy cut off by a crash or a power loss never looks like a file.
     */
    internal fun finish(tmp: String, blob: String, what: String) {
        if (!store.rename(tmp, blob)) throw IOException("Could not finish storing $what; the original was kept")
    }

    private fun scramblerFor(iv: ByteArray, size: Long, fmt: Int): ContentScrambler = when (fmt) {
        3 -> LightScrambler.of(keys.enc, iv, size)
        1, 2 -> Scrambler(keys.enc, iv, size, fmt == 2)
        else -> throw IllegalStateException("format $fmt")
    }

    /** CRC32 of the real content of a stored file, read back from the disk. Throws if it is short. */
    private fun checkContent(blob: String, iv: ByteArray, size: Long, fmt: Int): Long {
        val crc = CRC32()
        store.openRead(blob).use { f ->
            val stored = if (fmt == 3) size + BlobFooter.SIZE else size + BlobHeader.SIZE
            if (f.length < stored) throw IOException("The stored copy has the wrong size")
            LightReader(f, scramblerFor(iv, size, fmt), size, if (fmt == 3) 0L else BlobHeader.SIZE.toLong()).let { r ->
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
        if (e.fmt == 4) return boxes.reader(e)
        val blob = e.blob ?: throw IOException("Not a file")
        val iv = e.iv ?: throw IOException("Not a file")
        val f = store.openRead(blob)
        return try {
            LightReader(f, scramblerFor(iv, e.size, e.fmt), e.size, e.offset)
        } catch (t: Throwable) {
            runCatching { f.close() }
            throw t
        }
    }

    // ---------------------------------------------------------------- moving in by renaming (instant)

    /** Thrown by the test hook [crashAt] to act out a crash at a step of a move. */
    class Crash(step: Int) : IOException("Crash at step $step")

    /** Tests only: the step of [adopt] at which to act out a crash (0: none). */
    @Volatile var crashAt = 0
    private fun step(n: Int) { if (crashAt == n) throw Crash(n) }

    /**
     * Moves a file into the vault without copying it. [moveIn] renames it into the data folder under the name it is
     * given; when it cannot (the file is on another disk, or the place does not allow it), this returns null and
     * nothing has changed, so the caller copies the file instead. Then the file's first and last parts are scrambled
     * in place and its footer added: about as much writing as 2.5 MB, whatever the size of the file, so a whole film
     * goes in at once. A crash or power cut at any point is finished the next time the vault opens (see BlobFooter);
     * nothing is ever scrambled twice and the file is never lost.
     */
    fun adopt(dir: String, name: String, modified: Long, length: Long, moveBack: ((String) -> Boolean)? = null, moveIn: (String) -> Boolean): Entry? {
        if (length < 0) return null
        // Into an encrypted folder nothing is renamed: the caller copies the file, and every byte of it is encrypted.
        if (boxes.over(dir) != null) return null
        val free = store.freeSpace()
        if (free >= 0 && free < BlobFooter.HEAD + BlobFooter.TAIL + BlobFooter.SIZE + SPACE_MARGIN) return null
        val path = reservePath(dir, name)
        val id = newBlobName()
        synchronized(inFlight) { inFlight.add(id) }
        try {
            val jName = BlobStore.JOURNAL_PREFIX + id
            val mName = BlobStore.MOVING_PREFIX + id
            val e = synchronized(opLock) {
                val j = MoveJournal(path, modified, length, Rand.bytes(16))
                writeJournal(jName, j)
                val moved = runCatching { moveIn(mName) }.getOrDefault(false)
                if (!moved) {
                    runCatching { store.delete(jName) }
                    return null
                }
                try {
                    step(1)
                    val ft = store.openReadWrite(mName).use { f ->
                        // The file changed size since it was listed: note the length it really has before touching it.
                        val jj = if (f.length != length) j.with(f.length).also { writeJournal(BlobStore.FIX_PREFIX + id, it) } else j
                        convert(f, jj)
                    }
                    step(6)
                    if (!store.rename(mName, id)) throw IOException("Could not finish moving $name in")
                    dropJournals(id)
                    Entry(id, false, path, ft.length, modified, ft.length + ft.backup + BlobFooter.SIZE, -1, ft.iv, 3)
                } catch (c: Crash) {
                    throw c
                } catch (t: Throwable) {
                    // The file is in the vault's folder already: finish it from where it stopped, right now.
                    val done = finishOne(mName, id) ?: run {
                        if (undoMove(mName, id, moveBack)) throw IOException("$name could not be moved in; it was left where it was")
                        throw IOException("$name is in the vault now, but could not be finished yet; it will be when Vault opens again")
                    }
                    if (t is CheckFailedException) {
                        put(done)
                        changed()
                        throw IOException("$name is in the vault, but its start or end did not read back as it was; open it to check it")
                    }
                    done
                }
            }
            put(e)
            changed()
            return e
        } finally {
            synchronized(inFlight) { inFlight.remove(id) }
            release(path)
        }
    }

    private fun writeJournal(name: String, j: MoveJournal) {
        store.create(name).use { out -> out.write(j.bytes(keys.enc)); out.sync() }
    }

    private fun dropJournals(id: String) {
        runCatching { store.delete(BlobStore.FIX_PREFIX + id) }
        runCatching { store.delete(BlobStore.JOURNAL_PREFIX + id) }
    }

    /** The note for move [id]: the corrected one when there is one (a torn one counts as none), else the first. */
    private fun journalOf(id: String): MoveJournal? =
        readJournal(BlobStore.FIX_PREFIX + id) ?: readJournal(BlobStore.JOURNAL_PREFIX + id)

    /**
     * Finishes the cut-off move [id] (its file is [mName]), gives it its stored name and returns its entry; null when
     * it could not be finished now (it stays as it is, and is tried again at the next open).
     */
    private fun finishOne(mName: String, id: String): Entry? = runCatching {
        val j = journalOf(id)
        store.openReadWrite(mName).use { f -> recoverMove(f, id, j) }
        // The name is read (and, when its sealed copy is damaged, written again from the note) before the notes go.
        val b = ByteArray(BlobFooter.SIZE)
        val len = store.openRead(mName).use { f -> if (!readFully(f, f.length - BlobFooter.SIZE, b)) throw IOException("short"); f.length }
        val ft = runCatching { BlobFooter.parse(b, keys.enc) }.getOrNull() ?: run {
            val p = BlobFooter.peek(b) ?: throw IOException("A stored file is damaged")
            val note = j ?: throw IOException("A stored file is damaged")
            writeName(mName, false, p.iv, note.path, note.modified, 3)
            BlobFooter(p.salt, p.iv, p.length, p.backup, p.state, note.path, note.modified)
        }
        if (!store.rename(mName, id)) return@runCatching null
        dropJournals(id)
        Entry(id, false, ft.path, ft.length, ft.modified, len, -1, ft.iv, 3)
    }.getOrNull()

    /**
     * After a move in that could not be finished: when the file is still exactly as it was (no footer reached it, and
     * any bytes after it are the start of its own backup), it is cut back and moved back where it came from with
     * [moveBack], so it never sits hidden and unlisted. True when it was moved back.
     */
    private fun undoMove(mName: String, id: String, moveBack: ((String) -> Boolean)?): Boolean {
        if (moveBack == null) return false
        val j = journalOf(id) ?: return false
        val unchanged = runCatching {
            store.openReadWrite(mName).use { f ->
                val len = f.length
                if (len >= BlobFooter.SIZE) {
                    val b = ByteArray(BlobFooter.SIZE)
                    if (!readFully(f, len - BlobFooter.SIZE, b)) return@use false
                    if (BlobFooter.peek(b) != null) return@use false // a footer: scrambling may have begun
                }
                when {
                    len == j.length -> true
                    len > j.length && j.iv != null && isCutBackup(f, j.length, len, j.iv) -> { f.truncate(j.length); f.sync(); true }
                    else -> false
                }
            }
        }.getOrDefault(false)
        if (!unchanged || !runCatching { moveBack(mName) }.getOrDefault(false)) return false
        dropJournals(id)
        return true
    }

    private fun readJournal(name: String): MoveJournal? = runCatching {
        store.openRead(name).use { f ->
            val b = ByteArray(f.length.toInt())
            if (!readFully(f, 0, b)) null else MoveJournal.parse(b, keys.enc)
        }
    }.getOrNull()

    /**
     * Turns the plain file [f] (exactly [j].length bytes, never touched by Vault yet) into a v3 file in place:
     *  1. its head and tail, scrambled, are appended as a backup; synced
     *  2. the footer (state 1: being scrambled) after them; synced
     *  3. the scrambled head and tail written over the plain ones; synced
     *  4. the state set to 0 (one byte); synced
     *  5. the backup dropped: a new footer written where the backup starts, then the file cut after it.
     * Until 2 has reached the disk the content is untouched; from then on the backup is there to finish 3.
     * Files smaller than a footer keep their backup (step 5 would write over the footer it still needs).
     */
    private fun convert(f: RandomFile, j: MoveJournal): BlobFooter {
        val len = j.length
        val h = BlobFooter.head(len).toInt()
        val t = BlobFooter.tail(len).toInt()
        val b = h + t
        val iv = j.iv ?: Rand.bytes(16)
        val sc = LightScrambler(LightScrambler.pad(keys.enc, iv), len)
        val hb = ByteArray(h)
        val tb = ByteArray(t)
        if (!readFully(f, 0, hb) || !readFully(f, len - t, tb)) throw IOException("${j.path.substringAfterLast('/')} could not be read")
        val want = CRC32().also { it.update(hb); it.update(tb) }.value
        sc.apply(0, hb, 0, h)
        sc.apply(len - t, tb, 0, t)
        val footer = BlobFooter(salt, iv, len, b, if (b > 0) 1 else 0, j.path, j.modified)
        if (b > 0) {
            f.write(len, hb, 0, h)
            f.write(len + h, tb, 0, t)
            f.sync()
        }
        step(2)
        val fb = footer.bytes(keys.enc)
        f.write(len + b, fb, 0, fb.size)
        f.sync()
        step(3)
        // The head and tail are written from memory: the backup on the disk is only for a finish after a cut-off.
        settle(f, footer, mem = hb to tb)
        // Read back: the footer opens, and the scrambled parts unscramble to what was there.
        val back = ByteArray(BlobFooter.SIZE)
        if (!readFully(f, f.length - BlobFooter.SIZE, back)) throw IOException("The moved file could not be read back")
        val ft = BlobFooter.parse(back, keys.enc)
        if (ft.state != 0 || ft.length != len || ft.path != j.path) throw IOException("The moved file did not check out")
        val h2 = ByteArray(h)
        val t2 = ByteArray(t)
        if (!readFully(f, 0, h2) || !readFully(f, len - t, t2)) throw IOException("The moved file could not be read back")
        sc.apply(0, h2, 0, h)
        sc.apply(len - t, t2, 0, t)
        if (CRC32().also { it.update(h2); it.update(t2) }.value != want) throw CheckFailedException("The moved file did not check out")
        return ft
    }

    /**
     * Finishes a v3 file whose footer is at its end: when its state is 1, copies the backup over the head and tail
     * and sets the state to 0; then drops a backup of at least a footer's size. Safe to repeat at any point.
     * [known] is the footer when it is already parsed (else it is read, and [fallback] names it if its name is lost).
     */
    private fun settle(f: RandomFile, known: BlobFooter? = null, fallback: MoveJournal? = null, mem: Pair<ByteArray, ByteArray>? = null) {
        val at = f.length - BlobFooter.SIZE
        val raw = ByteArray(BlobFooter.SIZE)
        if (at < 0 || !readFully(f, at, raw)) throw IOException("A stored file is damaged")
        val p = BlobFooter.peek(raw) ?: throw IOException("A stored file is damaged")
        val len = p.length
        val h = BlobFooter.head(len).toInt()
        val t = BlobFooter.tail(len).toInt()
        if (p.state == 1) {
            if (p.backup != h + t) throw IOException("A stored file is damaged")
            val hb = mem?.first ?: ByteArray(h)
            val tb = mem?.second ?: ByteArray(t)
            if (mem == null && (!readFully(f, len, hb) || !readFully(f, len + h, tb))) throw IOException("A stored file is damaged")
            f.write(0, hb, 0, h)
            f.write(len - t, tb, 0, t)
            f.sync()
            step(4)
            f.write(at + 1, byteArrayOf(0), 0, 1)
            f.sync()
        }
        step(5)
        if (p.backup >= BlobFooter.SIZE) {
            val ft = known ?: runCatching { BlobFooter.parse(raw, keys.enc) }.getOrNull()
            val path = ft?.path ?: fallback?.path ?: childPath(RECOVERED, "file")
            val modified = ft?.modified ?: fallback?.modified ?: System.currentTimeMillis()
            val nb = BlobFooter(p.salt, p.iv, len, 0, 0, path, modified).bytes(keys.enc)
            f.write(len, nb, 0, nb.size)
            f.sync()
            f.truncate(len + BlobFooter.SIZE)
            f.sync()
        }
    }

    /**
     * Finishes every move-in that a crash or power cut stopped (runs when the vault opens, before it is listed).
     * A file still under its moving name is finished from where it was: from its footer's backup when the footer
     * reached the disk, else from the start (its content was not touched yet). Its sealed note says where it goes.
     */
    private fun finishPendingMoves() = synchronized(opLock) {
        val busy = synchronized(inFlight) { inFlight.toSet() }
        for (m in store.named(BlobStore.MOVING_PREFIX)) {
            val id = m.name.removePrefix(BlobStore.MOVING_PREFIX)
            if (id in busy) continue
            if (store.inRoot(m.name) && !store.relocate(m.name)) continue
            finishOne(m.name, id)
        }
        // Notes without a moving file: removed when the move finished (its stored file is there), or when the note is a
        // month old, or when it cannot be read (torn). A listing that missed a moving file (an I/O error) must never
        // cost a pending move its note.
        val moving = store.named(BlobStore.MOVING_PREFIX).map { it.name.removePrefix(BlobStore.MOVING_PREFIX) }.toSet()
        val stored = store.list().map { it.name }.toSet()
        val old = System.currentTimeMillis() - NOTE_AGE_MS
        for (prefix in listOf(BlobStore.JOURNAL_PREFIX, BlobStore.FIX_PREFIX)) for (j in store.named(prefix)) {
            val id = j.name.removePrefix(prefix)
            if (id in moving || id in busy) continue
            if (id in stored || (j.lastModified in 1 until old) || readJournal(j.name) == null) runCatching { store.delete(j.name) }
        }
    }

    private fun recoverMove(f: RandomFile, id: String, j: MoveJournal?) {
        val len = f.length
        if (len >= BlobFooter.SIZE) {
            val raw = ByteArray(BlobFooter.SIZE)
            val p = if (readFully(f, len - BlobFooter.SIZE, raw)) BlobFooter.peek(raw) else null
            if (p != null && p.salt.contentEquals(salt) && len == p.length + p.backup + BlobFooter.SIZE && (j == null || j.length == p.length)) {
                settle(f, null, j)
                return
            }
            // our own conversion (its footer carries the note's IV) under a salt that is not this
            // vault's means the vault was opened with a wrong salt: never convert it a second time.
            if (p != null && j?.iv != null && p.iv.contentEquals(j.iv) && len == p.length + p.backup + BlobFooter.SIZE) {
                throw IOException("A move under way does not match this vault's key file")
            }
        }
        // No footer reached the disk: nothing in the file was changed yet. Bytes after its noted length are cut off
        // from the backup only when they are that backup's start (worked out from the file and the noted IV);
        // otherwise they are the file's own (it grew before it was moved) and are kept.
        val note = j ?: MoveJournal(childPath(RECOVERED, id), System.currentTimeMillis(), len, Rand.bytes(16))
        val real = when {
            len > note.length && note.iv != null && isCutBackup(f, note.length, len, note.iv) -> { f.truncate(note.length); f.sync(); note }
            else -> note.with(len)
        }
        // A length or IV that no note holds yet is noted before anything changes: if this finish is cut off too, the
        // next open must find its footer and backup again, not take them for the file's own bytes.
        if (j == null || real.length != j.length) {
            runCatching { store.delete(BlobStore.FIX_PREFIX + id) }
            writeJournal(BlobStore.FIX_PREFIX + id, real)
        }
        convert(f, real)
    }

    /** True when the bytes of [f] from [length] to [end] are the start of the backup a move of [length] bytes writes. */
    private fun isCutBackup(f: RandomFile, length: Long, end: Long, iv: ByteArray): Boolean {
        val h = BlobFooter.head(length).toInt()
        val t = BlobFooter.tail(length).toInt()
        val b = h + t
        val extra = end - length
        if (extra > b + BlobFooter.SIZE) return false
        val want = ByteArray(b)
        val hb = ByteArray(h)
        val tb = ByteArray(t)
        if (!readFully(f, 0, hb) || !readFully(f, length - t, tb)) return false
        val sc = LightScrambler(LightScrambler.pad(keys.enc, iv), length)
        sc.apply(0, hb, 0, h)
        sc.apply(length - t, tb, 0, t)
        hb.copyInto(want, 0)
        tb.copyInto(want, h)
        val n = minOf(extra, b.toLong()).toInt()
        val got = ByteArray(n)
        if (!readFully(f, length, got)) return false
        // A byte still zero is a part of the backup that never reached the disk (a power cut can leave the file longer
        // than what was written into it); anything else that differs is the file's own.
        for (i in 0 until n) if (got[i] != want[i] && got[i] != 0.toByte()) return false
        return true
    }

    /** What [takeInbox] did. */
    class InboxResult {
        var files = 0
        var folders = 0
        /** Files that were copied in, because they could not be renamed in (another disk). */
        var copied = 0
        /** Items left for later because they were still changing (being copied in by a file manager). */
        var waiting = 0
        val failed = ArrayList<String>()
    }

    /**
     * Hides everything Tj put straight into the vault folder with a file manager (see BlobStore.inbox) in the vault
     * folder [dest], keeping its folders. A top item is taken only when nothing in it changed after [stableBefore]
     * (a file manager may still be copying it in). Files are renamed in ([adopt]); one that cannot be is copied,
     * checked, and only then deleted. A folder already in the vault with the same name is filled, not doubled.
     */
    fun takeInbox(dest: String, stableBefore: Long, onFile: (String) -> Unit = {}, cancelled: () -> Boolean = { false }): InboxResult {
        val r = InboxResult()
        val items = runCatching { store.inbox() }.getOrDefault(emptyList())
        if (items.isEmpty()) return r
        val top = { rel: String -> rel.substringBefore('/') }
        // Judged by files only: a folder moved in keeps its files' times, a folder still being copied in does not.
        // A time far in the future (a wrong clock) is not a file being written.
        val now = System.currentTimeMillis()
        val busyTops = items.filter { !it.isDir && it.lastModified > stableBefore && it.lastModified <= now + 5_000 }.map { top(it.rel) }.toSet()
        r.waiting = busyTops.size
        val take = items.filter { top(it.rel) !in busyTops }
        val made = HashMap<String, String>() // inbox folder -> folder in the vault
        made[""] = dest
        for (d in take.filter { it.isDir }.sortedBy { it.rel.count { c -> c == '/' } }) {
            if (cancelled()) return r
            val parent = made[parentOf(d.rel)] ?: continue
            val want = childPath(parent, Vault.sanitizeName(d.name))
            // An encrypted folder of that name is not filled: the folder comes in beside it, under a number.
            made[d.rel] = if (isDir(want) && boxes.at(want) == null) want else runCatching { mkdir(parent, d.name).path }.getOrElse { r.failed.add("${d.name}: ${it.message}"); continue }
            r.folders++
        }
        for (f in take.filter { !it.isDir }) {
            if (cancelled()) return r
            val dir = made[parentOf(f.rel)] ?: continue
            onFile(f.name)
            try {
                val e = adopt(dir, f.name, f.lastModified, f.length, { store.returnToInbox(it, f.rel) }) { tmp -> store.adoptInbox(f.rel, tmp, f.length, f.lastModified) }
                if (e == null) {
                    store.openInbox(f.rel).use { importStream(dir, f.name, it, f.length, f.lastModified, {}, cancelled) }
                    if (!store.deleteInbox(f.rel)) r.failed.add("${f.name}: it is in the vault now, but the original could not be removed")
                    r.copied++
                }
                r.files++
            } catch (c: CancelledException) {
                return r
            } catch (t: Throwable) {
                r.failed.add("${f.name}: ${t.message ?: "failed"}")
            }
        }
        for (d in take.filter { it.isDir }.sortedByDescending { it.rel.count { c -> c == '/' } }) runCatching { store.removeInboxDir(d.rel) }
        return r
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
    internal fun contentCrc(e: Entry): Long = checkContent(e.blob ?: throw IOException("Not a file"), e.iv!!, e.size, e.fmt)

    // ---------------------------------------------------------------- folders, rename, move, copy, delete

    fun mkdir(dir: String, name: String, into: Box? = null): Entry {
        val box = boxes.over(dir)
        boxes.checkStill(into, box)
        if (box != null) boxes.checkReady(box)
        val path = reservePath(dir, name)
        try {
            val e = if (box == null) writeDirRecord(path) else boxDirRecord(box, path)
            changed()
            return e
        } finally {
            release(path)
        }
    }

    private fun writeDirRecord(path: String): Entry = storeDirRecord(path).also { put(it) }

    private fun boxDirRecord(box: Box, path: String): Entry {
        val k = boxes.take(box)
        try { return boxes.write(box, k, path, true, null, 0, System.currentTimeMillis(), BoxWork()).also { put(it) } } finally { k.wipe() }
    }

    /** Stores a normal folder's record; the index is the caller's. */
    internal fun storeDirRecord(path: String): Entry {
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
        return Entry(blob, true, path, 0, now, BlobHeader.SIZE.toLong(), -1, null, 2)
    }

    /**
     * Points a stored file at a new path by rewriting only the sealed name part of its header (v1, v2, folders:
     * bytes 44 on) or footer (v3: bytes 56 to 2040). The kind, the IV and the content are never touched, so a
     * write cut off by a power loss loses at most the name, and [load] still finds the file.
     */
    private fun repoint(e: Entry, newPath: String): Entry {
        val blob = e.blob ?: return Entry(null, true, newPath, 0, e.modified, 0, 0, null)
        writeName(blob, e.isDir, e.iv, newPath, e.modified, e.fmt)
        return Entry(blob, e.isDir, newPath, e.size, e.modified, e.blobLength, -1, e.iv, e.fmt)
    }

    private fun writeName(blob: String, isDir: Boolean, iv: ByteArray?, path: String, modified: Long, fmt: Int) {
        if (fmt !in 1..3) throw IllegalStateException("format $fmt")
        store.openReadWrite(blob).use { f ->
            if (fmt == 3) {
                val at = f.length - BlobFooter.SIZE
                val old = ByteArray(BlobFooter.SIZE)
                if (at < 0 || !readFully(f, at, old)) throw IOException("A stored file is damaged")
                val p = BlobFooter.peek(old) ?: throw IOException("A stored file is damaged")
                val ft = BlobFooter(p.salt, p.iv, p.length, p.backup, p.state, path, modified).bytes(keys.enc)
                f.write(at + BlobFooter.AAD_END, ft, BlobFooter.AAD_END, BlobFooter.META_END - BlobFooter.AAD_END)
            } else {
                val h = BlobHeader(isDir, salt, iv ?: readIv(f), path, modified, fmt != 1).bytes(keys.enc)
                f.write(BlobHeader.AAD_END.toLong(), h, BlobHeader.AAD_END, BlobHeader.SIZE - BlobHeader.AAD_END)
            }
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

    private fun moveTree(e0: Entry, target: String): Unit = synchronized(opLock) {
        val e = entry(e0.path) ?: throw IOException("It is gone")
        val inBox = boxes.over(e.path)?.takeIf { it.path != e.path }
        if (inBox != null) { moveInBox(inBox, e, target); return }
        val below = boxes.under(e.path)
        boxes.checkMovable(below)
        val all = if (e.isDir) descendants(e.path) + e else listOf(e)
        val moved = ArrayList<Pair<String, Entry>>()
        val went = ArrayList<Pair<Box, String>>()
        try {
            // An encrypted folder moves by its record alone; the files in it know their place only from it. Until all is
            // written it stays where it was for everyone, and then it goes with all that is in it at once.
            for (b in below) {
                val np = target + b.path.substring(e.path.length)
                boxes.relocate(b, np)
                went.add(b to np)
            }
            for (x in all) {
                if (x.box != null) continue
                val np = target + x.path.substring(e.path.length)
                if (x.blob != null) moved.add(x.path to repoint(x, np))
                else moved.add(x.path to x) // implicit folder: follows its files
            }
        } finally {
            synchronized(lock) { for ((b, np) in went) boxes.moveTo(b, np); reindex(moved) }
        }
    }

    /** Whatever was rewritten, also before an error, is where its header now says. */
    private fun reindex(moved: List<Pair<String, Entry>>) = synchronized(lock) {
        for ((old, _) in moved) byPath.remove(old)
        for ((_, ne) in moved) if (ne.blob != null) boxes.place(ne)
        rebuildLocked()
    }

    /** A move or rename inside one encrypted folder: only the sealed names are written. */
    private fun moveInBox(box: Box, e: Entry, target: String) {
        boxes.checkReady(box)
        val k = boxes.take(box)
        val moved = ArrayList<Pair<String, Entry>>()
        try {
            for (x in if (e.isDir) descendants(e.path) + e else listOf(e)) {
                moved.add(x.path to if (x.blob == null) x else boxes.setPath(box, k, x, target + x.path.substring(e.path.length)))
            }
        } finally {
            k.wipe()
            reindex(moved)
        }
    }

    /** True when moving or copying [paths] to [destDir] takes files over the border of an encrypted folder: they are stored anew then. */
    fun crossesBox(paths: List<String>, destDir: String): Boolean {
        val to = boxes.over(destDir)
        return paths.any { p -> boxes.at(p) == null && boxes.over(p) !== to }
    }

    /**
     * Moves each path into [destDir]; returns how many moved. Skips a folder moved into itself. Over the border of an
     * encrypted folder each file is stored anew and checked before the old one goes; [work] follows and stops that.
     */
    fun move(paths: List<String>, destDir: String, work: BoxWork = BoxWork()): Int {
        if (!isDir(destDir)) throw IOException("That folder is gone")
        val to = boxes.over(destDir)
        if (to != null) {
            boxes.checkReady(to)
            // Looked at before the first one moves.
            for (p in paths) boxes.under(p).firstOrNull()?.let { throw IOException("An encrypted folder can't go inside another one (\"${it.name}\")") }
        }
        var n = 0
        try {
            for (p in paths) {
                val e = entry(p) ?: continue
                if (e.parent == destDir) continue
                if (e.isDir && isInside(destDir, e.path)) continue
                val from = if (e.isBox) null else boxes.over(e.path)
                val target = reservePath(destDir, e.name)
                try { if (from === to) moveTree(e, target) else carry(e, target, to, true, work); n++ } finally { release(target) }
            }
        } finally {
            if (n > 0 || to != null || paths.any { boxes.over(it) != null }) changed()
        }
        return n
    }

    /** Copies each path into [destDir]: stored bytes as they are, then checked; from or into an encrypted folder each file is stored anew. */
    fun copy(paths: List<String>, destDir: String, progress: (Int) -> Unit = {}, cancelled: () -> Boolean = { false }): Int {
        if (!isDir(destDir)) throw IOException("That folder is gone")
        val to = boxes.over(destDir)
        if (to != null) boxes.checkReady(to)
        for (p in paths) boxes.under(p).firstOrNull()?.let { throw IOException("The encrypted folder \"${it.name}\" can't be copied as a whole. Open it and copy what is in it.") }
        var n = 0
        for (p in paths) {
            val e = entry(p) ?: continue
            if (e.isDir && isInside(destDir, e.path)) continue
            val target = reservePath(destDir, e.name)
            try {
                if (to != null || boxes.over(e.path) != null) carry(e, target, to, false, BoxWork({}, progress, cancelled))
                else if (!e.isDir) copyFile(e, target, progress, cancelled) else {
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

    /** What [make] stored, with its new name on the disk for sure: what it was made from is about to be deleted. */
    internal fun storeSurely(make: () -> Entry): Entry {
        val e = make()
        try { store.openReadWrite(e.blob!!).use { it.sync() } } catch (t: Throwable) { runCatching { store.delete(e.blob!!) }; throw t }
        return e
    }

    /** An error when there is no room for another stored file of [size] bytes. */
    internal fun needRoom(size: Long, name: String) {
        val free = store.freeSpace()
        if (free >= 0 && free < size + BlobFooter.SIZE + SPACE_MARGIN) throw NoSpaceException("Not enough free space for $name")
    }

    /**
     * Stores [e] (a file, or a folder with all that is in it) anew at [target], in the encrypted folder [to] or, when that is
     * null, the normal way. With [remove], each old file goes once its new one is checked and on the disk; a folder's
     * record goes last. Cut off, every file is there at least once: here, there, or both.
     */
    private fun carry(e: Entry, target: String, to: Box?, remove: Boolean, w: BoxWork) {
        val k = to?.let { boxes.take(it) }
        try {
            val all = if (e.isDir) listOf(e) + descendants(e.path).sortedBy { it.path.length } else listOf(e)
            for (d in all) if (d.isDir) {
                val np = target + d.path.substring(e.path.length)
                put(if (k == null) storeSurely { storeDirRecord(np) } else boxes.write(to, k, np, true, null, 0, d.modified, w))
            }
            for (x in all) if (!x.isDir) {
                val np = target + x.path.substring(e.path.length)
                var f = x
                while (true) f = carryOne(f, np, to, k, remove, w) ?: break
            }
            if (remove) for (d in all.filter { it.isDir }.sortedByDescending { it.path.length }) if (d.blob != null) removeStored(d)
        } finally {
            k?.wipe()
        }
    }

    /** One file of [carry]; the version to carry in its place when another app saved the file while it was copied, else null. */
    private fun carryOne(f: Entry, np: String, to: Box?, k: BoxKeys?, remove: Boolean, w: BoxWork): Entry? {
        if (w.cancelled()) throw CancelledException()
        w.onFile(f.name)
        val ne = reader(f).use { r ->
            if (k != null) boxes.write(to!!, k, np, false, r.inputStream(), f.size, f.modified, w)
            else {
                needRoom(f.size, f.name)
                storeSurely { writeBlob(np, r.inputStream(), f.size, f.modified, w.progress, w.cancelled) }
            }
        }
        if (!remove) { put(ne); return null }
        return synchronized(opLock) {
            // Its encrypted folder was locked in this moment: an address another app has for the file could not go with it. It stays where it was.
            if (f.box?.isOpen == false || ne.box?.isOpen == false) {
                if (ne.box != null) boxes.drop(ne.box, ne.blob!!) else runCatching { store.delete(ne.blob!!) }
                throw CancelledException()
            }
            val saved = synchronized(lock) {
                byPath[f.path]?.takeIf { it.blob != f.blob && it.blob != null && !it.isDir && byPath.values.none { x -> x.blob == f.blob } }
            }
            if (saved != null) { if (ne.box != null) boxes.drop(ne.box, ne.blob!!) else runCatching { store.delete(ne.blob!!) } }
            else { put(ne); storedAnew(f, ne); removeStored(f) }
            saved
        }
    }

    /** Deletes the stored file of [e] and takes it out of the index, if it is still the same one. */
    private fun removeStored(e: Entry): Boolean = synchronized(opLock) {
        val blob = e.blob ?: return false
        val ok = store.delete(blob)
        if (ok) synchronized(lock) {
            e.box?.let { boxes.forget(it, blob) }
            byPath.values.firstOrNull { it.blob == blob }?.let { byPath.remove(it.path); rebuildLocked() }
        }
        ok
    }

    /** Copies a stored file as it is stored (no unscrambling), under a new name, then checks the copy. */
    private fun copyFile(e: Entry, newPath: String, progress: (Int) -> Unit, cancelled: () -> Boolean) {
        if (e.fmt !in 1..3) throw IllegalStateException("format ${e.fmt}")
        val src = e.blob ?: return
        val free = store.freeSpace()
        if (free >= 0 && free < e.blobLength + SPACE_MARGIN) throw NoSpaceException("Not enough free space to copy ${e.name}")
        val blob = newBlobName()
        val tmp = BlobStore.TEMP_PREFIX + blob
        var created = false
        // The stored bytes of the content: after the header (v1, v2), or before the footer (v3).
        val from = e.offset
        val to = from + e.size
        try {
            val srcCrc = CRC32()
            store.openRead(src).use { f ->
                if (f.length < to) throw IOException("${e.name} is shorter than it should be")
                store.create(tmp).use { out ->
                    created = true
                    if (e.fmt != 3) out.write(BlobHeader(false, salt, e.iv!!, newPath, e.modified, e.fmt == 2).bytes(keys.enc))
                    val buf = ByteArray(BUF)
                    var pos = from
                    while (pos < to) {
                        if (cancelled()) throw CancelledException()
                        val n = f.read(pos, buf, 0, minOf(buf.size.toLong(), to - pos).toInt())
                        if (n <= 0) throw IOException("${e.name} is shorter than it should be")
                        srcCrc.update(buf, 0, n)
                        out.write(buf, 0, n)
                        pos += n
                        progress(n)
                    }
                    if (e.fmt == 3) {
                        out.sync() // the content is on the disk before the footer that vouches for it
                        out.write(BlobFooter(salt, e.iv!!, e.size, 0, 0, newPath, e.modified).bytes(keys.enc))
                    }
                    out.sync()
                }
            }
            val dst = CRC32()
            store.openRead(tmp).use { f ->
                val buf = ByteArray(BUF)
                var pos = from
                while (pos < to) {
                    val n = f.read(pos, buf, 0, minOf(buf.size.toLong(), to - pos).toInt())
                    if (n <= 0) break
                    dst.update(buf, 0, n)
                    pos += n
                }
            }
            if (dst.value != srcCrc.value) throw IOException("The copy of ${e.name} did not match")
            finish(tmp, blob, e.name)
            val len = if (e.fmt == 3) e.size + BlobFooter.SIZE else e.size + BlobHeader.SIZE
            put(Entry(blob, false, newPath, e.size, e.modified, len, -1, e.iv, e.fmt))
        } catch (t: Throwable) {
            if (created) runCatching { store.delete(tmp) }
            throw t
        }
    }

    /**
     * Deletes each path (folders with everything inside). Returns how many stored files were removed. An encrypted folder
     * at or below one of them, open or locked, goes only when [withBoxes] says so; else nothing at all is deleted.
     */
    fun delete(paths: List<String>, withBoxes: Boolean = false): Int {
        if (!withBoxes) paths.flatMap { boxes.under(it) }.distinct().takeIf { it.isNotEmpty() }?.let { throw HoldsBoxException(it.joinToString { b -> "\"${b.name}\"" }) }
        var n = 0
        for (p in paths) synchronized(opLock) {
            val e = entry(p) ?: return@synchronized
            val below = boxes.under(e.path)
            if (below.isNotEmpty() && !withBoxes) throw HoldsBoxException(below.joinToString { b -> "\"${b.name}\"" })
            for (b in below) n += boxes.delete(b)
            if (e.isBox) return@synchronized
            val all = if (e.isDir) descendants(e.path) + e else listOf(e)
            for (x in all) {
                val blob = x.blob ?: continue
                if (store.delete(blob)) { n++; x.box?.let { boxes.forget(it, blob) } }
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
            store.delete(blob).also { if (it) { e.box?.let { b -> boxes.forget(b, blob) }; if (cur != null) put0Remove(cur.path) } }
        }
        if (ok) changed()
        return ok
    }

    private fun put0Remove(path: String) = synchronized(lock) { byPath.remove(path); rebuildLocked() }

    // ---------------------------------------------------------------- upkeep (runs in the background)


    enum class Upkeep { DID_ONE, NOTHING_LEFT, STOPPED }

    /** Files stored by 1.0.3 or 1.0.4 (formats v1 and v2), still waiting for [upgradeOne] to re-store them in v3. */
    fun olderFormat(): List<Entry> = synchronized(lock) { byPath.values.filter { isOld(it) } }

    /** Formats 1 and 2, and only they: a file of an encrypted folder (4) must never be stored anew the light way. */
    private fun isOld(e: Entry) = !e.isDir && e.blob != null && (e.fmt == 1 || e.fmt == 2)

    /** Of [olderFormat], those the last tries could not do (no free space for a second copy, or a read error). */
    fun upgradeSkipped(): Int = synchronized(lock) { skipped.size }

    /**
     * Re-stores one file of 1.0.3 or 1.0.4 in the light format v3, so it opens as fast as a new one: a new copy is
     * written under a temporary name, read back and checked, given its real name, and only then is the old copy
     * removed. Stops (and removes the unfinished copy) as soon as [stop] says so. A crash at any point leaves the
     * file whole: either the old copy, or both (then [load] shows one and the next call removes the other).
     */
    fun upgradeOne(stop: () -> Boolean = { false }): Upkeep {
        val left = synchronized(lock) { if (leftovers.isEmpty()) null else leftovers.removeAt(0) }
        if (left != null) { settleLeftover(left); return Upkeep.DID_ONE }
        val e = synchronized(lock) { byPath.values.firstOrNull { isOld(it) && it.blob !in skipped } }
            ?: return Upkeep.NOTHING_LEFT
        val oldBlob = e.blob!!
        val free = store.freeSpace()
        if (free >= 0 && free < e.blobLength + SPACE_MARGIN) { synchronized(lock) { skipped.add(oldBlob) }; return Upkeep.DID_ONE }
        var w: Written? = null
        try {
            w = reader(e).use { r -> r.inputStream().let { writeTemp(e.path, it, e.size, e.modified, {}, stop) } }
            if (stop()) throw CancelledException()
            val done = w
            synchronized(opLock) {
                val cur = synchronized(lock) { byPath.values.firstOrNull { it.blob == oldBlob } }
                if (cur == null) { runCatching { store.delete(done.tmp) }; w = null; return Upkeep.DID_ONE } // deleted or replaced meanwhile
                if (cur.path != e.path || cur.modified != e.modified) writeName(done.tmp, false, done.iv, cur.path, cur.modified, 3)
                finish(done.tmp, done.blob, e.name)
                w = null
                val ne = Entry(done.blob, false, cur.path, cur.size, cur.modified, cur.size + BlobFooter.SIZE, -1, done.iv, 3)
                synchronized(lock) { byPath[cur.path] = ne; rebuildLocked() }
                storedAnew(cur, ne)
                // If this delete fails, the next load sees the same file twice and settles it.
                runCatching { store.delete(oldBlob) }
            }
            changed()
            return Upkeep.DID_ONE
        } catch (c: CancelledException) {
            w?.let { runCatching { store.delete(it.tmp) } }
            return Upkeep.STOPPED
        } catch (t: Throwable) {
            w?.let { runCatching { store.delete(it.tmp) } }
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
            put(Entry(old.blob, false, p, old.size, old.modified, old.blobLength, old.blobModified, old.iv, old.fmt))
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
