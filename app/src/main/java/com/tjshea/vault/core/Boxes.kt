package com.tjshea.vault.core

import java.io.IOException
import java.io.InputStream
import java.util.Arrays
import java.util.zip.CRC32

/** An encrypted folder with a password of its own. Its files are in the index only while it is open. */
class Box internal constructor(internal var record: BoxRecord, path: String) {
    val id: String = record.hexId
    /** Where the folder is in the vault. */
    @Volatile var path: String = path
        internal set
    /** Where it was before it was last moved: a file finished in that moment still gives this place. */
    internal var was: String? = null
    val name: String get() = path.substringAfterLast('/')
    @Volatile internal var keys: BoxKeys? = null
    val isOpen: Boolean get() = keys != null
    /** It is no encrypted folder any more (emptied, or its encryption turned off): closed, but not locked. */
    @Volatile var gone = false
        internal set
    /** Turning the encryption off was begun and not finished. Never gone on with unasked: someone who knows the vault's code could have written this. */
    val turningOff: Boolean get() = record.state == BoxRecord.TURNING_OFF

    /** The stored files that hold [record], and other records of the same generation (never written by Vault itself; tried too). */
    internal var copies: List<String> = emptyList()
    internal var twins: List<BoxRecord> = emptyList()
    /** Seen when the vault was opened: copies of the record are missing, or older ones are still there. */
    internal var mend = false
    /** Its stored files (all of them, open or locked). */
    internal val blobs = HashMap<String, BlobInfo>()
    /** Finished files that never got their real name (cut off at the last step). */
    internal val temps = ArrayList<BlobInfo>()
    /** While locked: what is still stored the normal way under its path (encrypting it was cut off). While open that is in the index. */
    internal val hidden = ArrayList<Entry>()
    /** Second copies of a file, normal ones beside the encrypted one: work that was cut off before the older copy went. */
    internal val doubles = ArrayList<Entry>()
    /** Normal records of folders that the box has a record of too. */
    internal val oldDirs = ArrayList<Entry>()
    /** Its own stored files that are not needed any more (the normal copy, or another record of the folder, is there) but could not be deleted. */
    internal val stale = HashSet<String>()
    /** False when nothing under its path is stored the normal way, so that this need not be looked up again and again. */
    internal var mixed = false
    /** Files that could not be read when it was opened. */
    @Volatile var unreadable = 0
        internal set
}

/** How a long piece of work on a box is followed and stopped. */
class BoxWork(val onFile: (String) -> Unit = {}, val progress: (Int) -> Unit = {}, val cancelled: () -> Boolean = { false })

/** What such work did. What is not done stays as it was, readable, and the work can go on later. */
class BoxResult {
    var done = 0
    val failed = ArrayList<String>()
    var cancelled = false
    var noSpace = false
    /** True when nothing is left to do. */
    var finished = false
}

/** Something with an encrypted folder in it was to be deleted without saying so. */
class HoldsBoxException(names: String) : IOException("It holds the encrypted folder $names")

/**
 * The encrypted folders of a vault: opening and locking them, and everything that writes in them or moves files over
 * their border. Design and reasons: research/ENCRYPTED_FOLDERS_2026-12-28.md. Rules all of this keeps:
 *  - a copy is written, synced, read back and compared before what it was made from is deleted;
 *  - whoever works with the keys has a copy of its own ([take]), so that locking never pulls them away in mid-write;
 *  - a record (the box's key) is never deleted before its follower is on the disk, and a retired one never at all.
 * The index and [all] are guarded by the vault's lock; stored files are changed under its opLock, as everywhere.
 */
class Boxes internal constructor(private val v: Vault) {
    private val all = LinkedHashMap<String, Box>()
    private val vaultKey get() = v.keys.enc
    private val routeKey by lazy { BoxFile.routeKey(v.keys.enc) }
    @Volatile private var closed = false

    /** Encrypted files whose folder's key record is missing; and encrypted files that do not say whose they are. */
    @Volatile var orphans = 0
        private set
    private var unrouted: List<BlobInfo> = emptyList()
    private var orphanBlobs: List<Pair<String, BlobInfo>> = emptyList()

    // ------------------------------------------------------------ looking up

    fun list(): List<Box> = synchronized(v.lock) { all.values.toList() }
    /** The box whose folder is [path]. */
    fun at(path: String): Box? = synchronized(v.lock) { all.values.firstOrNull { it.path == path } }
    /** The box that [path] is, or is in. */
    fun over(path: String): Box? = synchronized(v.lock) { all.values.firstOrNull { isInside(path, it.path) } }
    /** Every box at or below [path]. */
    fun under(path: String): List<Box> = synchronized(v.lock) { all.values.filter { isInside(it.path, path) } }

    /** Files still stored the normal way in [box] (its encryption was cut off), and old copies still to be removed. */
    fun unfinished(box: Box): Int = synchronized(v.lock) {
        box.hidden.count { !it.isDir } + box.doubles.size + (if (box.isOpen) normalIn(box).count { !it.isDir } else 0)
    }

    /** True when there is anything at all left to do, folders' records included. */
    private fun leftovers(box: Box): Boolean = synchronized(v.lock) {
        box.hidden.isNotEmpty() || box.doubles.isNotEmpty() || box.oldDirs.isNotEmpty() || (box.isOpen && normalIn(box).isNotEmpty())
    }

    /** True while [box] can be worked in: open, and neither encrypting nor turning off is under way. */
    fun ready(box: Box): Boolean = box.isOpen && !box.turningOff && !leftovers(box)

    /** How many stored files [box] has and how big they are; known while it is locked too. */
    fun stored(box: Box): Pair<Int, Long> = synchronized(v.lock) { box.blobs.size to box.blobs.values.sumOf { it.length } }

    /** With the lock held: normal stored files and folders under an open box. */
    private fun normalIn(box: Box): List<Entry> = if (!box.mixed) emptyList() else
        v.byPath.values.filter { it.box == null && it.blob != null && it.path != box.path && isInside(it.path, box.path) }.also { box.mixed = it.isNotEmpty() }

    /** An error when what was meant for the encrypted folder [into] would now go anywhere else: that one was moved or deleted. */
    internal fun checkStill(into: Box?, over: Box?) {
        if (into != null && over !== into) throw IOException("The encrypted folder it was meant for was moved or deleted; nothing was stored")
    }

    /** A copy of the subkeys of [box] for one piece of work; the caller wipes it. */
    internal fun take(box: Box): BoxKeys = synchronized(v.lock) { box.keys?.copy() } ?: throw BoxLockedException()

    /** A code for handing out a file of a box to another app: says nothing without the password. */
    fun openCode(e: Entry): ByteArray {
        val k = take(e.box ?: throw IOException("Not in an encrypted folder"))
        try { return hmac(k.open, "vault-open:" + e.blob) } finally { k.wipe() }
    }

    private fun rootEntry(box: Box, modified: Long) = Entry(null, true, box.path, 0, modified, 0, 0, null, 4, box)

    private fun rel(box: Box, path: String): String {
        val dir = box.path
        if (path == dir || !isInside(path, dir)) throw IOException("The folder was moved meanwhile; try again")
        return path.substring(dir.length + 1)
    }

    /**
     * With the lock held: puts [e] in the index, unless it belongs under a folder that was locked meanwhile (then nothing of
     * it may show: an encrypted file is found again when the folder is opened, a normal one waits there as unfinished).
     */
    internal fun place(e: Entry) {
        val b = e.box
        if (b != null) {
            if (!b.isOpen) return
            val was = b.was
            val p = if (was != null && !isInside(e.path, b.path) && isInside(e.path, was)) b.path + e.path.substring(was.length) else e.path
            if (isInside(p, b.path)) v.byPath[p] = if (p == e.path) e else e.at(p)
            return
        }
        val over = if (e.blob == null || all.isEmpty()) null else over(e.path)
        if (over?.isOpen == true) over.mixed = true
        if (over == null || over.isOpen) v.byPath[e.path] = e else if (over.hidden.none { it.blob == e.blob }) over.hidden.add(e)
    }

    // ------------------------------------------------------------ building the index

    /** What [Vault.load] finds of the boxes while it goes through the stored files. */
    internal inner class Scan(cached: Map<String, Pair<BlobInfo, String>>) {
        private val known = cached
        private val records = ArrayList<Pair<BlobInfo, BoxRecord>>()
        private val files = ArrayList<Pair<BlobInfo, String>>()
        private val lost = ArrayList<BlobInfo>()
        private val temps = ArrayList<Pair<BlobInfo, String>>()
        private val tempRecords = ArrayList<Pair<BlobInfo, BoxRecord>>()

        /** True when the list of last time says that [b], unchanged since, is a box's file. */
        fun known(b: BlobInfo): Boolean {
            val c = known[b.name] ?: return false
            if (c.first.length != b.length || c.first.lastModified != b.lastModified) return false
            files.add(b to c.second)
            return true
        }

        /** Takes [b] when it belongs to a box; [start] is its first bytes. A record that cannot be read answers false: it counts as unreadable. */
        fun take(b: BlobInfo, start: ByteArray): Boolean {
            if (BoxFile.looksLike(start)) {
                val id = routeOf(b.name)
                if (id == null) lost.add(b) else files.add(b to id)
                return true
            }
            if (!BoxRecord.looksLike(start)) return false
            records.add(b to (readRecord(b.name) ?: return false))
            return true
        }

        /** Takes a file whose first bytes say nothing any more, when one of its other two header blocks says that it is a box's. */
        fun damaged(b: BlobInfo): Boolean {
            if (b.length < BoxFile.HEAD) return false
            files.add(b to (routeOf(b.name) ?: return false))
            return true
        }

        /** True for a finished file of a box under a temporary name (its header is written last): kept for when the box is opened. */
        fun temp(t: BlobInfo): Boolean {
            val start = ByteArray(8)
            v.store.openRead(t.name).use { f -> if (!Vault.readFully(f, 0, start)) return false }
            if (BoxFile.looksLike(start)) { temps.add(t to (routeOf(t.name) ?: return true)); return true }
            if (!BoxRecord.looksLike(start)) return false
            tempRecords.add(t to (readRecord(t.name) ?: return false))
            return true
        }

        /** Makes the boxes, and takes what is under them out of [fresh] and [dupes]. */
        fun settle(fresh: HashMap<String, Entry>, dupes: ArrayList<Entry>) {
            val made = ArrayList<Box>()
            val filesOf = files.groupBy({ it.second }, { it.first })
            // A record that only exists under a temporary name counts when files need it and there is no other.
            for ((t, r) in tempRecords) if (r.hexId in filesOf && records.none { it.second.hexId == r.hexId } && v.store.rename(t.name, t.name.removePrefix(BlobStore.TEMP_PREFIX))) {
                records.add(BlobInfo(t.name.removePrefix(BlobStore.TEMP_PREFIX), t.length, t.lastModified) to r)
            } else runCatching { v.store.delete(t.name) } // a change that was cut off before it counted
            for ((id, rs) in records.groupBy { it.second.hexId }) {
                val top = rs.maxOf { it.second.generation }
                val newest = rs.filter { it.second.generation == top }.sortedBy { bytesToHex(it.second.wrapNonce) }
                val r = newest[0].second
                val mine = filesOf[id].orEmpty()
                val retired = r.state == BoxRecord.RETIRED
                if (retired && mine.isEmpty()) { // a copy that was cut off before the folder went: what it was made from is elsewhere
                    for ((t, tid) in temps) if (tid == id) runCatching { v.store.delete(t.name) }
                    continue
                }
                val b = Box(if (retired) r.with(top, BoxRecord.NORMAL, RECOVERED_BOX) else r, "")
                b.copies = newest.filter { it.second.sameAs(r) }.map { it.first.name }
                b.mend = !retired && (b.copies.size < BoxRecord.COPIES || rs.size > newest.size)
                b.twins = newest.map { it.second }.filter { !it.sameLock(r) }.distinctBy { bytesToHex(it.wrapNonce) }
                for (f in mine) b.blobs[f.name] = f
                for ((t, tid) in temps) if (tid == id) b.temps.add(t)
                made.add(b)
            }
            made.sortBy { it.record.path.length }
            for ((i, b) in made.withIndex()) {
                val before = made.subList(0, i)
                var want = b.record.path.ifEmpty { RECOVERED_BOX }
                before.firstOrNull { isInside(want, it.path) && want != it.path }?.let { want = childPath(parentOf(it.path), want.substringAfterLast('/')) }
                var p = want
                var n = 2
                // A normal folder that has the number already keeps it.
                while (before.any { it.path == p } || fresh[p]?.isDir == false || (p != want && fresh.keys.any { isInside(it, p) })) p = v.numbered(want, n++)
                b.path = p
            }
            for (b in made) {
                val it = fresh.values.iterator()
                while (it.hasNext()) {
                    val e = it.next()
                    if (!isInside(e.path, b.path)) continue
                    if (e.path == b.path) b.oldDirs.add(e) else b.hidden.add(e)
                    it.remove()
                }
                val d = dupes.iterator()
                while (d.hasNext()) { val e = d.next(); if (isInside(e.path, b.path)) { b.doubles.add(e); d.remove() } }
            }
            for (b in made) fresh[b.path] = rootEntry(b, records.firstOrNull { it.first.name in b.copies }?.first?.lastModified ?: 0)
            synchronized(v.lock) {
                for (b in all.values) { b.keys?.wipe(); b.keys = null }
                all.clear()
                for (b in made) all[b.id] = b
                orphanBlobs = files.filter { f -> all[f.second] == null }.map { it.second to it.first }
                unrouted = lost
                orphans = orphanBlobs.size + lost.size
            }
        }
    }

    /** The lines of the list of names ([Vault.cacheBytes]) for the boxes' files: which box each belongs to, never a name. */
    internal fun cacheLines(sb: StringBuilder) {
        fun line(b: BlobInfo, id: String) { if (b.lastModified > 0) sb.append(CACHE_MARK).append('\t').append(b.name).append('\t').append(b.length).append('\t').append(b.lastModified).append('\t').append(id).append('\n') }
        for (box in all.values) for (b in box.blobs.values) line(b, box.id)
        for ((id, b) in orphanBlobs) line(b, id)
    }

    private fun routeOf(name: String): String? = runCatching {
        v.store.openRead(name).use { f ->
            val b = ByteArray(BoxFile.HEAD)
            var got = 0
            while (got < b.size) { val n = f.read(got.toLong(), b, got, b.size - got); if (n <= 0) break; got += n }
            (0 until got / BoxFile.BLOCK).firstNotNullOfOrNull { BoxFile.route(b, it * BoxFile.BLOCK, routeKey, v.salt) }?.let { bytesToHex(it) }
        }
    }.getOrNull()

    private fun readRecord(name: String): BoxRecord? = runCatching {
        v.store.openRead(name).use { f ->
            if (f.length != BoxRecord.SIZE.toLong()) return null
            val b = ByteArray(BoxRecord.SIZE)
            if (!Vault.readFully(f, 0, b)) null else BoxRecord.parse(b, vaultKey, v.salt)
        }
    }.getOrNull()

    // ------------------------------------------------------------ records

    /** The records of the box [id] on the disk right now. */
    private fun recordsOf(id: String): List<Pair<String, BoxRecord>> =
        v.store.list().filter { it.length == BoxRecord.SIZE.toLong() }.mapNotNull { b -> readRecord(b.name)?.takeIf { it.hexId == id }?.let { b.name to it } }

    /** Writes [n] copies of [r] under temporary names, synced and read back. */
    private fun writeCopies(r: BoxRecord, n: Int = BoxRecord.COPIES): List<String> {
        val made = ArrayList<String>()
        try {
            repeat(n) {
                val tmp = BlobStore.TEMP_PREFIX + v.newBlobName()
                made.add(tmp)
                v.store.create(tmp).use { out -> out.write(r.bytes(vaultKey, v.salt)); out.sync() }
                if (readRecord(tmp)?.sameAs(r) != true) throw IOException("The folder's key could not be written")
            }
            return made
        } catch (t: Throwable) {
            for (m in made) runCatching { v.store.delete(m) }
            throw t
        }
    }

    /** Gives written copies their real names: from the first one on, the record counts. Returns the names. */
    private fun commit(temps: List<String>): List<String> {
        val done = ArrayList<String>()
        for (t in temps) {
            val name = t.removePrefix(BlobStore.TEMP_PREFIX)
            val ok = runCatching { v.store.rename(t, name) && run { syncFile(name); true } }.getOrDefault(false)
            // One whose name may not have reached the disk does not count.
            if (ok) done.add(name) else for (n in listOf(t, name)) runCatching { v.store.delete(n) }
        }
        if (done.isEmpty()) throw IOException("The folder's key could not be saved; nothing was changed")
        return done
    }

    /** A rename reaches the disk with the next sync of that file (as Transfers.syncToDisk does outside the vault). */
    private fun syncFile(name: String) = v.store.openReadWrite(name).use { it.sync() }

    /**
     * Replaces the record of [box] by [next]. [check] sees the new record as read back from the disk before it counts.
     * The records on the disk are looked at again first: another Vault object may have changed them.
     */
    private fun replaceRecord(box: Box, next: BoxRecord, stop: () -> Boolean = { false }, check: (BoxRecord) -> Unit = {}) {
        val temps = writeCopies(next)
        try {
            check(readRecord(temps[0]) ?: throw IOException("The folder's key could not be read back"))
            synchronized(v.opLock) {
                val now = recordsOf(box.id)
                val top = now.maxOfOrNull { it.second.generation } ?: throw IOException("The folder's key record could not be read; nothing was changed")
                if (top != box.record.generation || top + 1 != next.generation || now.none { it.second.generation == top && it.second.sameLock(box.record) }) {
                    throw IOException("The folder's key was changed meanwhile; lock Vault, open it again and try once more")
                }
                if (stop()) throw CancelledException()
                val names = commit(temps)
                box.record = next
                box.copies = names
                box.twins = emptyList()
                if (names.size >= 2) for ((n, r) in now) if (r.generation < next.generation) runCatching { v.store.delete(n) }
            }
        } catch (t: Throwable) {
            for (m in temps) runCatching { v.store.delete(m) } // those that got their real name have none of these any more
            throw t
        }
    }

    /** Writes missing copies of each box's record again, and only then removes older generations. Never needs a password. */
    internal fun mend() {
        for (box in list()) if (box.mend) runCatching {
            synchronized(v.opLock) {
                val now = recordsOf(box.id)
                val top = now.maxOfOrNull { it.second.generation } ?: return@synchronized
                if (top != box.record.generation) return@synchronized
                val good = now.filter { it.second.sameAs(box.record) }.map { it.first }
                if (good.isEmpty()) return@synchronized
                box.copies = if (good.size >= BoxRecord.COPIES) good else good + commit(writeCopies(box.record, BoxRecord.COPIES - good.size))
                if (box.copies.size >= 2) for ((n, r) in now) if (r.generation < top) runCatching { v.store.delete(n) }
                box.mend = false
            }
        }
    }

    // ------------------------------------------------------------ making, opening, locking

    private fun checkPassword(p: CharArray) {
        passwordProblem(p)?.let { throw IOException(it) }
    }

    /** Proves [again] (typed a second time) on the record as it is on the disk: it must give the same key. */
    private fun prove(r: BoxRecord, again: ByteArray, key: ByteArray, stop: () -> Boolean) {
        val k = r.unlock(again, stop) ?: throw IOException("The two passwords are not the same")
        val same = k.contentEquals(key)
        Arrays.fill(k, 0)
        if (!same) throw IOException("The folder's key did not check out; nothing was changed")
    }

    /** Makes a new, empty encrypted folder [name] in [dir], open. Slow on purpose (the password step runs twice). */
    fun create(dir: String, name: String, password: CharArray, again: CharArray, stop: () -> Boolean = { false }): Box {
        checkPassword(password)
        fun fits() {
            if (!v.isDir(dir)) throw IOException("That folder is gone")
            if (over(dir) != null) throw IOException("An encrypted folder can't be inside another one")
        }
        fits()
        val path = v.reservePath(dir, name)
        try {
            return make(path, password, again, stop, ::fits)
        } finally {
            v.release(path)
        }
    }

    /**
     * Turns the folder [path] into an encrypted one, open. What is in it is still stored the normal way after this:
     * [encryptRest] does the work.
     */
    fun convert(path: String, password: CharArray, again: CharArray, stop: () -> Boolean = { false }): Box {
        checkPassword(password)
        if (path.isEmpty()) throw IOException("The whole vault can't be made an encrypted folder; pick a folder in it")
        fun fits() {
            if (v.entry(path)?.isDir != true) throw IOException("That folder is gone, or has another name now. Nothing was changed.")
            if (over(path) != null) throw IOException("This folder is encrypted already, or inside an encrypted one")
            under(path).firstOrNull()?.let { throw IOException("It holds the encrypted folder \"${it.name}\". Move that one out first.") }
        }
        fits()
        return make(path, password, again, stop, ::fits)
    }

    /** [fits] is asked again when the slow password step is over: a rename may have ended meanwhile. */
    private fun make(path: String, password: CharArray, again: CharArray, stop: () -> Boolean, fits: () -> Unit): Box {
        val p1 = passwordBytes(password)
        val p2 = passwordBytes(again)
        var key: ByteArray? = null
        var temps: List<String> = emptyList()
        try {
            val (r, k) = BoxRecord.create(path, p1, stop)
            key = k
            temps = writeCopies(r)
            prove(readRecord(temps[0]) ?: throw IOException("The folder's key could not be read back"), p2, k, stop)
            val box = Box(r, path)
            synchronized(v.opLock) {
                fits()
                if (stop()) throw CancelledException()
                box.copies = commit(temps)
                synchronized(v.lock) {
                    if (closed) throw CancelledException()
                    v.byPath[path]?.let { if (it.blob != null) box.oldDirs.add(it) }
                    all[box.id] = box
                    box.keys = BoxKeys.of(k)
                    box.mixed = true
                    v.byPath[path] = rootEntry(box, System.currentTimeMillis())
                    v.rebuildLocked()
                }
            }
            v.changed()
            return box
        } catch (t: Throwable) {
            for (m in temps) runCatching { v.store.delete(m) }
            throw t
        } finally {
            Arrays.fill(p1, 0); Arrays.fill(p2, 0); key?.let { Arrays.fill(it, 0) }
        }
    }

    /** Opens [box]; false when the password is wrong. Slow on purpose; [stop] ends it early (a [CancelledException]). */
    fun open(box: Box, password: CharArray, stop: () -> Boolean = { false }): Boolean {
        if (box.isOpen) return true
        val pw = passwordBytes(password)
        val key = try {
            (listOf(box.record) + box.twins).firstNotNullOfOrNull { it.unlock(pw, stop) } ?: return false
        } finally {
            Arrays.fill(pw, 0)
        }
        val keys = BoxKeys.of(key)
        Arrays.fill(key, 0)
        try {
            val id = box.record.id
            val names = ArrayList<Entry>()
            var bad = 0
            val h = ByteArray(BoxFile.HEAD)
            for (b in synchronized(v.lock) { box.blobs.values.toList() }) {
                if (stop()) throw CancelledException()
                val e = runCatching { entryOf(box, b, h, keys, id) }.getOrNull()
                if (e == null) bad++ else names.add(e)
            }
            // Files whose blocks no longer say whose they are, but whose name this box's key opens.
            val mine = ArrayList<BlobInfo>()
            for (b in synchronized(v.lock) { unrouted }) runCatching { entryOf(box, b, h, keys, id, sure = true) }.getOrNull()?.let { names.add(it); mine.add(b) }
            finishTemps(box, names, h, keys, id)
            synchronized(v.lock) {
                if (closed || all[box.id] !== box || stop()) throw CancelledException()
                for (b in mine) box.blobs[b.name] = b
                unrouted = unrouted - mine.toSet()
                orphans = orphanBlobs.size + unrouted.size
                box.unreadable = bad
                enter(box, names)
                box.keys = keys.copy()
                v.rebuildLocked()
            }
            v.changed()
            return true
        } finally {
            keys.wipe()
        }
    }

    /** The entry of the stored file [b], its path still inside the box. [sure]: only when its name opens. */
    private fun entryOf(box: Box, b: BlobInfo, h: ByteArray, k: BoxKeys, id: ByteArray, sure: Boolean = false): Entry? {
        val len = v.store.openRead(b.name).use { f -> if (!Vault.readFully(f, 0, h)) return null; f.length }
        val r = BoxFile.read(h, k, routeKey, v.salt, id)
        val n = r.name
        if (n == null && sure) return null
        val stream = r.stream ?: return null
        if (n == null) {
            val size = BoxFile.contentLength(len)
            if (size < 0) return null
            return Entry(b.name, false, childPath(Vault.RECOVERED, b.name), size, b.lastModified, len, b.lastModified, stream, 4, box)
        }
        return Entry(b.name, n.isDir, n.rel, if (n.isDir) 0 else n.length, n.modified, len, b.lastModified, stream, 4, box)
    }

    /** Files of [box] that were finished but never got their real name: kept, unless the same file is there already. */
    private fun finishTemps(box: Box, names: ArrayList<Entry>, h: ByteArray, k: BoxKeys, id: ByteArray) {
        for (t in synchronized(v.lock) { box.temps.toList() }) runCatching {
            val e = entryOf(box, t, h, k, id, sure = true) ?: return@runCatching
            if (names.any { it.path == e.path && it.size == e.size && it.modified == e.modified && it.isDir == e.isDir }) v.store.delete(t.name)
            else {
                val real = t.name.removePrefix(BlobStore.TEMP_PREFIX)
                if (!v.store.rename(t.name, real)) return@runCatching
                names.add(Entry(real, e.isDir, e.path, e.size, e.modified, e.blobLength, -1, e.iv, 4, box))
                synchronized(v.lock) { box.blobs[real] = BlobInfo(real, e.blobLength, -1) }
            }
            synchronized(v.lock) { box.temps.remove(t) }
        }
    }

    /** With the lock held: puts the files of [box] ([names], paths inside it) and what was hidden under it into the index. */
    private fun enter(box: Box, names: List<Entry>) {
        box.stale.clear()
        // Of two files of one name the later one gets it (a save that was cut off before the old version went).
        for (n in names.sortedWith(compareBy<Entry> { it.path.length }.thenByDescending { it.modified })) {
            val want = childPath(box.path, n.path)
            var p = want
            var i = 2
            while (v.byPath.containsKey(p)) p = v.numbered(want, i++)
            if (p != want && n.isDir && v.byPath[want]?.isDir == true) { box.stale.add(n.blob!!); continue } // a folder's record twice: one is enough
            v.byPath[p] = n.at(p)
        }
        if (box.hidden.isNotEmpty()) box.mixed = true
        for (e in box.hidden) {
            val there = v.byPath[e.path]
            when {
                there == null -> v.byPath[e.path] = e
                there.isDir && e.isDir -> box.oldDirs.add(e)
                !there.isDir && !e.isDir && there.size == e.size && there.modified == e.modified -> box.doubles.add(e)
                else -> { var p: String; var i = 2; do { p = v.numbered(e.path, i++) } while (v.byPath.containsKey(p)); v.byPath[p] = e.at(p) }
            }
        }
        box.hidden.clear()
    }

    /** Locks [box]: its files leave the index, its keys are overwritten. Work under way in it stops at its next step. */
    fun close(box: Box) {
        synchronized(v.lock) { shut(box); v.rebuildLocked() }
        v.changed()
    }

    private fun shut(box: Box) {
        val k = box.keys ?: return
        box.keys = null
        k.wipe()
        val it = v.byPath.values.iterator()
        while (it.hasNext()) {
            val e = it.next()
            if (e.isBox || (e.box !== box && !isInside(e.path, box.path))) continue
            if (e.box == null && e.blob != null) box.hidden.add(e)
            it.remove()
        }
    }

    /** The vault locks: every box, for good (this Vault object opens none again). */
    fun closeAll() = synchronized(v.lock) {
        closed = true
        val open = all.values.filter { it.isOpen }
        for (b in open) shut(b)
        if (open.isNotEmpty()) v.rebuildLocked()
    }

    /** Changes the password; false when [old] is wrong. The files are not touched: only the lock around the box's key is new. */
    fun changePassword(box: Box, old: CharArray, new: CharArray, again: CharArray, stop: () -> Boolean = { false }): Boolean {
        checkPassword(new)
        val o = passwordBytes(old); val n = passwordBytes(new); val a = passwordBytes(again)
        var key: ByteArray? = null
        try {
            // Both of one moment: while a folder above gets another name, the record is ahead of the path.
            val (base, at) = synchronized(v.opLock) { box.record to box.path }
            key = base.unlock(o, stop) ?: return false
            val next = BoxRecord.lock(base.id, base.generation + 1, at, key, n, stop).with(base.generation + 1, base.state)
            replaceRecord(box, next, stop) { prove(it, a, key, stop) }
            return true
        } finally {
            Arrays.fill(o, 0); Arrays.fill(n, 0); Arrays.fill(a, 0); key?.let { Arrays.fill(it, 0) }
        }
    }

    // ------------------------------------------------------------ files in a box

    /** An error unless something may be added or changed in [box] now. */
    internal fun checkReady(box: Box) {
        if (!box.isOpen) throw BoxLockedException()
        if (!ready(box)) throw IOException("The encryption of \"${box.name}\" is not finished yet. Open the folder and let Vault finish first.")
    }

    /**
     * Writes [input] as a new stored file of [box] for [path] and checks it: written, synced, header written last, synced,
     * then read back from the disk as a whole (every seal, the length, and the CRC32 against what came in) before it gets
     * its real name. On any failure nothing of it stays and the error is thrown. The index is the caller's.
     */
    internal fun write(box: Box, k: BoxKeys, path: String, isDir: Boolean, input: InputStream?, expected: Long, modified: Long, w: BoxWork, blob: String = v.newBlobName()): Entry {
        val name = path.substringAfterLast('/')
        val rel = rel(box, path)
        val session = box.keys ?: throw BoxLockedException()
        val halt = { w.cancelled() || box.keys !== session }
        val free = v.store.freeSpace()
        if (free >= 0 && free < BoxFile.storedLength(maxOf(0, expected)) + Vault.SPACE_MARGIN) throw NoSpaceException("Not enough free space for $name")
        val id = box.record.id
        val tmp = BlobStore.TEMP_PREFIX + blob
        var created = false
        try {
            val stream = BoxFile.newStream()
            val crc = CRC32()
            var total = 0L
            v.store.create(tmp).use { out ->
                created = true
                out.write(ByteArray(BoxFile.HEAD))
                val sink = BoxFile.Writer(out, BoxFile.contentKey(k, id, stream), stream)
                if (input != null) {
                    val buf = ByteArray(Vault.BUF)
                    while (true) {
                        if (halt()) throw CancelledException()
                        val n = input.read(buf)
                        if (n < 0) break
                        if (n == 0) continue
                        crc.update(buf, 0, n)
                        sink.write(buf, 0, n)
                        total += n
                        w.progress(n)
                    }
                }
                sink.finish()
                out.sync()
            }
            if (expected >= 0 && total != expected) throw IOException("Only part of $name could be read")
            val header = BoxFile.header(vaultKey, v.salt, id, k, stream, BoxName(1, isDir, modified, total, rel))
            v.store.openReadWrite(tmp).use { f ->
                if (f.length != BoxFile.storedLength(total)) throw IOException("The stored copy of $name has the wrong size")
                f.write(0, header, 0, header.size)
                f.sync()
            }
            // Back from the disk, with nothing taken from above but the keys.
            v.store.openRead(tmp).use { f ->
                val h = ByteArray(BoxFile.HEAD)
                if (!Vault.readFully(f, 0, h)) throw IOException("The stored copy of $name is short")
                val r = BoxFile.read(h, k, routeKey, v.salt, id)
                val n = r.name
                if (n == null || r.stream == null || n.rel != rel || n.length != total || n.isDir != isDir || BoxFile.contentLength(f.length) != total ||
                    BoxFile.route(h, 0, routeKey, v.salt)?.contentEquals(id) != true) throw IOException("The stored copy of $name did not check out")
                val back = CRC32()
                val rd = BoxReader(f, BoxFile.contentKey(k, id, r.stream), r.stream, total) { true }
                val buf = ByteArray(Vault.BUF)
                var pos = 0L
                rd.checkEmpty()
                while (pos < total) {
                    if (halt()) throw CancelledException()
                    val m = rd.read(pos, buf, 0, buf.size)
                    if (m <= 0) throw IOException("The stored copy of $name is short")
                    back.update(buf, 0, m)
                    pos += m
                }
                if (back.value != crc.value) throw IOException("The stored copy of $name did not match; the original was kept")
            }
            if (halt()) throw CancelledException()
            v.finish(tmp, blob, name)
            syncFile(blob)
            val len = BoxFile.storedLength(total)
            synchronized(v.lock) { box.blobs[blob] = BlobInfo(blob, len, -1) }
            return Entry(blob, isDir, childPath(box.path, rel), total, modified, len, -1, stream, 4, box)
        } catch (t: Throwable) {
            // Under whichever of its two names it is: both are this file's own random name.
            if (created && !runCatching { v.store.delete(tmp) }.getOrDefault(false)) drop(box, blob)
            throw t
        }
    }

    /** Deletes a stored file of [box]; false when it could not be. */
    internal fun drop(box: Box, blob: String): Boolean {
        val ok = runCatching { v.store.delete(blob) }.getOrDefault(false)
        if (ok) synchronized(v.lock) { box.blobs.remove(blob) }
        return ok
    }

    internal fun forget(box: Box, blob: String) = synchronized(v.lock) { box.blobs.remove(blob) }

    /** Gives a file or folder of an open box a new path in the same box: only its sealed name is written. */
    internal fun setPath(box: Box, k: BoxKeys, e: Entry, path: String): Entry {
        val blob = e.blob ?: return e.at(path)
        val h = ByteArray(BoxFile.HEAD)
        val id = box.record.id
        v.store.openReadWrite(blob).use { f ->
            if (!Vault.readFully(f, 0, h)) throw IOException("A stored file is damaged")
            val now = BoxFile.read(h, k, routeKey, v.salt, id)
            BoxFile.rename(f, h, now, k, routeKey, v.salt, id, BoxName((now.name?.seq ?: 0) + 1, e.isDir, e.modified, e.size, rel(box, path)))
        }
        synchronized(v.lock) { box.blobs[blob] = BlobInfo(blob, e.blobLength, -1) }
        return Entry(blob, e.isDir, path, e.size, e.modified, e.blobLength, -1, e.iv, 4, box)
    }

    internal fun reader(e: Entry): ContentReader {
        val box = e.box!!
        val stream = e.iv ?: throw IOException("Not a file")
        val session = box.keys ?: throw BoxLockedException()
        val k = take(box)
        val key = try { BoxFile.contentKey(k, box.record.id, stream) } finally { k.wipe() }
        val f = v.store.openRead(e.blob!!)
        try {
            if (BoxFile.contentLength(f.length) != e.size) throw DamagedException()
            return BoxReader(f, key, stream, e.size) { box.keys === session }
        } catch (t: Throwable) {
            runCatching { f.close() }
            throw t
        } finally {
            Arrays.fill(key, 0)
        }
    }

    // ------------------------------------------------------------ the folder itself: moved, deleted

    /** An error when one of [boxes] is not finished: what still lies under its path the normal way would be left behind. */
    internal fun checkMovable(boxes: List<Box>) {
        for (b in boxes) if (b.turningOff || leftovers(b)) throw IOException("The encryption of \"${b.name}\" is not finished yet. Open the folder and let Vault finish first.")
    }

    /** With the opLock held: the record of [box] says that its folder is at [path]; what is shown follows with [moveTo]. No file is touched. */
    internal fun relocate(box: Box, path: String) = replaceRecord(box, box.record.with(box.record.generation + 1, path = path))

    /** With the lock held: [box] and all that is shown of it is at [path], in one step, so that nothing of it is ever seen outside it. */
    internal fun moveTo(box: Box, path: String) {
        val was = box.path
        val own = v.byPath.values.filter { it.box === box }
        for (e in own) v.byPath.remove(e.path)
        box.was = was
        box.path = path
        v.byPath[path] = rootEntry(box, System.currentTimeMillis())
        for (e in own) if (!e.isBox) (path + e.path.substring(was.length)).let { v.byPath[it] = e.at(it) }
    }

    /**
     * Deletes [box] with every encrypted file in it, open or locked. What is in its folder but was never encrypted
     * stays, as normal files. Returns how many stored files went.
     */
    internal fun delete(box: Box): Int = synchronized(v.opLock) {
        var n = 0
        try {
            for (blob in synchronized(v.lock) { box.blobs.keys.toList() }) if (drop(box, blob)) n++
        } finally {
            // Also when it ends here: what is gone must not be shown.
            synchronized(v.lock) { v.byPath.values.removeAll { it.box === box && it.blob != null && it.blob !in box.blobs }; v.rebuildLocked() }
        }
        for (t in synchronized(v.lock) { box.temps.toList() }) runCatching { v.store.delete(t.name) }
        // The folder's own normal record, left by a conversion that was cut off, only stays when there is something in it.
        if (synchronized(v.lock) { box.hidden.isEmpty() && box.doubles.isEmpty() && (!box.isOpen || normalIn(box).isEmpty()) }) {
            for (d in synchronized(v.lock) { box.oldDirs.toList() }) if (v.store.delete(d.blob!!)) synchronized(v.lock) { box.oldDirs.remove(d) }
        }
        if (!retire(box)) throw IOException("Some files of \"${box.name}\" could not be deleted; try again")
        n
    }

    /** True when [box] has no stored file any more, by a fresh look at the disk. */
    internal fun isEmptyOnDisk(box: Box): Boolean {
        val others = synchronized(v.lock) {
            val s = v.byPath.values.mapNotNullTo(HashSet()) { if (it.box == null) it.blob else null }
            for (b in all.values) if (b !== box) s.addAll(b.blobs.keys)
            s
        }
        for (b in v.store.list()) {
            if (synchronized(v.lock) { b.name in box.blobs }) return false
            if (b.name in others || b.length < BoxFile.HEAD) continue
            if (routeOf(b.name) == box.id) return false
        }
        return true
    }

    /**
     * With the opLock held: takes [box] out of the vault when a fresh look at the disk finds no file of it any more. Its record is marked as
     * retired and kept: should a file turn up after all, the box comes back with it. False when there still is one.
     */
    private fun retire(box: Box): Boolean {
        if (!isEmptyOnDisk(box)) return false
        replaceRecord(box, box.record.with(box.record.generation + 1, BoxRecord.RETIRED, ""))
        synchronized(v.lock) {
            box.gone = true
            if (box.isOpen) shut(box)
            all.remove(box.id)
            v.byPath.remove(box.path)
            for (e in box.oldDirs) if (e.path == box.path) v.byPath[e.path] = e
            for (e in box.hidden + box.doubles + box.oldDirs.filter { it.path != box.path }) {
                var p = e.path
                var i = 2
                while (v.byPath.containsKey(p)) p = v.numbered(e.path, i++)
                if (p == e.path || !e.isDir) v.byPath[p] = e.at(p)
            }
            v.rebuildLocked()
        }
        return true
    }

    /** Removes [box] after everything in it was moved out; does nothing while a stored file of it is left. */
    fun removeIfEmpty(box: Box): Boolean {
        val gone = synchronized(v.opLock) { !leftovers(box) && runCatching { retire(box) }.getOrDefault(false) }
        if (gone) v.changed()
        return gone
    }

    // ------------------------------------------------------------ encrypting what is there, turning it off

    /** [old] was stored anew as [new]: the index shows the new one, and only then the old stored file goes. */
    private fun swap(old: Entry, new: Entry) = synchronized(v.opLock) {
        val there = synchronized(v.lock) {
            (v.byPath[old.path]?.blob == old.blob).also { if (it) { v.byPath.remove(old.path); place(new); v.rebuildSoon() } }
        }
        if (!there) { // deleted, or its folder was locked: the old one stays as it is, the new copy goes
            // After the vault was locked another Vault object may have gone on here and removed the old copy: then the new one is the only one.
            if (closed && runCatching { v.store.openRead(old.blob!!).close() }.isFailure) return@synchronized
            new.box?.let { drop(it, new.blob!!) } ?: v.store.delete(new.blob!!)
            return@synchronized
        }
        v.storedAnew(old, new)
        val gone = old.box?.let { drop(it, old.blob!!) } ?: v.store.delete(old.blob!!)
        // It could not be deleted: it is a second copy now, looked at again the next time.
        if (!gone) synchronized(v.lock) {
            if (old.box != null) old.box.stale.add(old.blob!!)
            else over(old.path)?.let { (if (old.isDir) it.oldDirs else it.doubles).add(old) }
        }
    }

    /** True when both hold the same bytes (read from the disk, both as a whole). */
    private fun sameContent(a: Entry, b: Entry, stop: () -> Boolean): Boolean {
        if (a.size != b.size) return false
        v.reader(a).use { x ->
            v.reader(b).use { y ->
                val p = ByteArray(Vault.BUF); val q = ByteArray(Vault.BUF)
                var pos = 0L
                while (pos < a.size) {
                    if (stop()) throw CancelledException()
                    val n = minOf(p.size.toLong(), a.size - pos).toInt()
                    for ((r, buf) in listOf(x to p, y to q)) {
                        var got = 0
                        while (got < n) { val m = r.read(pos + got, buf, got, n - got); if (m <= 0) throw IOException("${a.name} is shorter than it should be"); got += m }
                    }
                    for (i in 0 until n) if (p[i] != q[i]) return false
                    pos += n
                }
            }
        }
        return true
    }

    /**
     * Copies left by work that was cut off. Where the two hold the same bytes, one goes: the normal one, or, when the
     * encryption is being turned off, the encrypted one. Where they differ, or one can't be read, both are kept, one under a numbered name.
     */
    private fun settleDoubles(box: Box, turningOff: Boolean, w: BoxWork, r: BoxResult) {
        for (s in synchronized(v.lock) { box.stale.toList() }) if (drop(box, s)) synchronized(v.lock) { box.stale.remove(s) }
        for (d in synchronized(v.lock) { box.doubles.toList() }) {
            if (w.cancelled()) throw CancelledException()
            val there = v.entry(d.path)
            try {
                val same = there != null && !there.isDir && there.blob != d.blob && try {
                    sameContent(there, d, w.cancelled)
                } catch (e: Exception) {
                    if (e is CancelledException || e is BoxLockedException) throw e
                    false
                }
                synchronized(v.opLock) {
                    when {
                        same && turningOff && there!!.box != null -> {
                            synchronized(v.lock) { v.byPath.remove(d.path); place(d); v.rebuildLocked() }
                            v.storedAnew(there, d)
                            drop(box, there.blob!!)
                        }
                        same -> {
                            v.storedAnew(d, there)
                            if (!v.store.delete(d.blob!!)) throw IOException("the old copy could not be deleted")
                        }
                        else -> synchronized(v.lock) {
                            var p = d.path
                            var i = 2
                            while (v.byPath.containsKey(p)) p = v.numbered(d.path, i++)
                            place(d.at(p))
                            v.rebuildLocked()
                        }
                    }
                    synchronized(v.lock) { box.doubles.remove(d) }
                }
            } catch (c: CancelledException) {
                throw c
            } catch (l: BoxLockedException) {
                throw CancelledException()
            } catch (t: Throwable) {
                r.failed.add("${d.name}: ${t.message ?: "could not be compared"}")
            }
        }
    }

    /** Runs [step] for each of [list]; what fails is noted and the rest goes on. */
    private fun each(list: List<Entry>, w: BoxWork, r: BoxResult, step: (Entry) -> Unit) {
        for (e in list) { // one that does not fit does not end it: the smaller ones after it may, and each gives its room back
            if (w.cancelled()) throw CancelledException()
            if (!e.isDir) w.onFile(e.name)
            try {
                step(e)
                if (!e.isDir) r.done++
            } catch (c: CancelledException) {
                throw c
            } catch (l: BoxLockedException) {
                throw CancelledException()
            } catch (n: NoSpaceException) {
                r.noSpace = true
                r.failed.add("${e.name}: not enough free space")
            } catch (t: Throwable) {
                r.failed.add("${e.name}: ${t.message ?: "failed"}")
            }
        }
    }

    /**
     * Encrypts what is still stored the normal way in the open [box], file by file: the encrypted copy is written and
     * checked, then the normal one deleted. Can be stopped and cut off anywhere and goes on from there the next time.
     */
    fun encryptRest(box: Box, w: BoxWork = BoxWork()): BoxResult = work(box, w) { k, r ->
        if (box.turningOff) state(box, BoxRecord.NORMAL)
        settleDoubles(box, false, w, r)
        val left = synchronized(v.lock) { normalIn(box) }
        each(left.filter { it.isDir }.sortedBy { it.path.length }, w, r) { e -> swap(e, write(box, k, e.path, true, null, 0, e.modified, w)) }
        for (d in synchronized(v.lock) { box.oldDirs.toList() }) if (v.store.delete(d.blob!!)) synchronized(v.lock) { box.oldDirs.remove(d) }
        each(left.filter { !it.isDir }, w, r) { e -> swap(e, v.reader(e).use { rd -> write(box, k, e.path, false, rd.inputStream(), e.size, e.modified, w) }) }
        r.finished = !leftovers(box)
    }

    /**
     * Turns the encryption of the open [box] off: each file is stored the normal way again and checked, then the encrypted
     * one deleted; at the end the folder is a normal one.
     */
    fun turnOff(box: Box, w: BoxWork = BoxWork()): BoxResult = work(box, w) { _, r ->
        if (!box.turningOff) state(box, BoxRecord.TURNING_OFF)
        settleDoubles(box, true, w, r)
        val left = synchronized(v.lock) { v.byPath.values.filter { it.box === box && it.blob != null } }
        val folders = synchronized(v.lock) { box.oldDirs.associateBy { it.path } }
        each(left.filter { it.isDir }.sortedBy { it.path.length }, w, r) { e ->
            val n = folders[e.path] ?: v.storeSurely { v.storeDirRecord(e.path) }
            swap(e, n)
            synchronized(v.lock) { box.oldDirs.remove(folders[e.path]) }
        }
        each(left.filter { !it.isDir }, w, r) { e ->
            v.needRoom(e.size, e.name)
            swap(e, v.reader(e).use { rd -> v.storeSurely { v.writeBlob(e.path, rd.inputStream(), e.size, e.modified, w.progress, w.cancelled) } })
        }
        if (r.failed.isEmpty() && !r.noSpace && synchronized(v.lock) { box.doubles.isEmpty() && v.byPath.values.none { it.box === box && it.blob != null } }) synchronized(v.opLock) {
            if (isEmptyOnDisk(box)) {
                if (synchronized(v.lock) { box.oldDirs.none { it.path == box.path } }) v.storeSurely { v.storeDirRecord(box.path) }.let { d -> synchronized(v.lock) { box.oldDirs.add(d) } }
                r.finished = retire(box)
            } else r.failed.add("${box.name}: some of its files could not be read, so it stays an encrypted folder")
        }
    }

    private fun state(box: Box, state: Int) = synchronized(v.opLock) { replaceRecord(box, box.record.with(box.record.generation + 1, state)) }

    private fun work(box: Box, w: BoxWork, body: (BoxKeys, BoxResult) -> Unit): BoxResult {
        val r = BoxResult()
        val k = take(box)
        try {
            body(k, r)
        } catch (c: CancelledException) {
            r.cancelled = true
        } finally {
            k.wipe()
            synchronized(v.lock) { v.rebuildLocked() }
            v.changed()
        }
        return r
    }

    companion object {
        /** How fast this device opens the content of encrypted folders, in MB a second, measured in memory on 8 MB. */
        fun speed(): Double {
            val stream = BoxFile.newStream()
            val key = Rand.bytes(32)
            val sealed = java.io.ByteArrayOutputStream(BoxFile.SEG * 4)
            val n = 3 * BoxFile.SEG
            BoxFile.Writer(sealed, key, stream).run { write(ByteArray(n), 0, n); finish() }
            val b = ByteArray(BoxFile.HEAD) + sealed.toByteArray()
            val mem = object : RandomFile {
                override val length get() = b.size.toLong()
                override fun read(pos: Long, buf: ByteArray, off: Int, len: Int): Int { System.arraycopy(b, pos.toInt(), buf, off, len); return len }
                override fun write(pos: Long, buf: ByteArray, off: Int, len: Int) = throw IOException()
                override fun sync() {}
                override fun truncate(size: Long) = throw IOException()
                override fun close() {}
            }
            val r = BoxReader(mem, key, stream, n.toLong()) { true }
            val out = ByteArray(BoxFile.SEG)
            val rounds = 43
            val t0 = System.nanoTime()
            for (i in 0 until rounds) for (seg in 0L..2L) r.read(BoxFile.segmentStart(seg), out, 0, 1)
            val s = (System.nanoTime() - t0) / 1e9
            return if (s <= 0) 0.0 else rounds * n / 1048576.0 / s
        }

        /** What a box is called whose record no longer says where it was. */
        const val RECOVERED_BOX = "Recovered encrypted folder"
        internal const val CACHE_MARK = "box"
        const val MIN_PASSWORD = 8

        /** Why [p] can't be a new password, or null when it can. */
        fun passwordProblem(p: CharArray): String? = when {
            p.size < MIN_PASSWORD -> "Use at least $MIN_PASSWORD characters"
            p.all { it.isDigit() } -> "Only digits can be guessed in hours. Add letters or words."
            p.first().isWhitespace() || p.last().isWhitespace() -> "The password can't begin or end with a space"
            else -> null
        }
    }
}
