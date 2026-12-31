package com.tjshea.vault.core

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.PublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import java.util.Arrays
import java.util.zip.CRC32
import javax.crypto.KeyAgreement

/**
 * Saves of other apps that come while Vault is locked (or can't store them): they wait here, in the app's private storage, until it is
 * opened. Two kinds of files, both named by the code of the address the other app has (it says nothing about the file):
 *  - open/<code>, a note for each file opened to be changed: a public key and, sealed with the vault's key (or with that of its encrypted
 *    folder), the private key and which file it is. A file keeps its address when it is saved, although it is stored anew then: the address
 *    its new stored file would have had is a small file that names the one it has;
 *  - late/<code>.f, a whole save that takes the place of the file (.s: the same, but an app was given the older content since), and
 *    late/<code>.u, .2.u and so on, saves that go next to it. Encrypted with the note's public key: Vault itself can't read them before
 *    the PIN (the folder's password) was typed. The content is laid out as in an encrypted folder (BoxFile), each part checked by its seal;
 *  - going/<code>-<run>-<number>, an empty file for as long as an app has written something that is not stored yet. One of an earlier run of
 *    Vault says that it was ended in the middle of that ([cutOff]).
 * Of the whole saves of a file only the newest waits. Nothing here is the only copy of anything else: the version in the vault stays until
 * a save is in. [put], [store], [deliver] and the like are for one thread at a time: the caller sees to that. The rest is safe from any thread.
 */
class SaveBox(dir: File) {
    private val notes = File(dir, "open")
    private val late = File(dir, "late")
    private val going = File(dir, "going")
    /** This run of Vault, in the names of what is in [going]. */
    private val run = Rand.hex(4)
    private val number = java.util.concurrent.atomic.AtomicInteger()

    /** [WHOLE]: it takes the place of the file. Next to the file go [UNFINISHED], what an app had written when it was cut off, and [OTHER], a whole version of a file that someone else saved meanwhile. */
    enum class Kind { WHOLE, UNFINISHED, OTHER }

    /** A save that waits; [beside]: to go next to the file. */
    class Late(val code: String, val beside: Boolean, val time: Long, val size: Long, internal val file: File)

    /** What became of a save that waited: it is [stored] now, or it was [damaged] and is gone. */
    class Delivered(val code: String, val beside: Boolean, val time: Long, val name: String, val stored: Entry?) {
        val damaged: Boolean get() = stored == null
    }

    private class Note(val boxId: ByteArray, val publicKey: ByteArray, val sealed: ByteArray, val front: ByteArray)
    private class Secret(val privateKey: ByteArray, val blob: String, val path: String, val size: Long, val modified: Long, val next: String)

    // ------------------------------------------------------------ notes

    /** True when the address [code] was given out for changing a file. */
    fun has(code: String): Boolean = isCode(code) && File(notes, code).isFile

    /** True when the file with the address [code] is one of an encrypted folder. */
    fun encrypted(code: String): Boolean = isCode(code) && runCatching { read(code).boxId.isNotEmpty() }.getOrDefault(false)

    /** The code of the address for [e]: made with the vault's key (in an encrypted folder with that folder's own), always the same for a file. */
    fun codeFor(v: Vault, e: Entry): String {
        val own = ownCode(v, e)
        val code = runCatching { File(notes, own).takeIf { it.isFile && it.length() == (SAME.size + own.length).toLong() }?.readBytes() }.getOrNull()
            ?.takeIf { it.copyOf(SAME.size).contentEquals(SAME) }?.let { String(it, SAME.size, own.length, Charsets.US_ASCII) }?.takeIf { has(it) } ?: own
        // Vault was ended between "the new version is in" and "the old one is gone": both are files now, and the address is the newer one's.
        val now = if (has(code) && v.entry(e.path)?.blob == e.blob) origin(v, code)?.let { v.find(it) } else null
        return if (now == null || now.blob == e.blob) code else bytesToHex(hmac(v.keys.enc, "vault-open-older:$own")).take(24)
    }

    private fun ownCode(v: Vault, e: Entry): String =
        bytesToHex(if (e.box != null) v.boxes.openCode(e) else hmac(v.keys.enc, "vault-open:" + (e.blob ?: e.path))).take(24)

    /**
     * Notes which file of [v] the address [code] stands for, now and after each change. [next]: the name of a new version that is about to be
     * stored. The key stays the same as long as the file is under the same lock, or a save waits that only this key opens.
     */
    @Synchronized fun note(v: Vault, code: String, e: Entry, next: String = "") {
        if (!isCode(code) || e.blob == null) throw IOException("Not a file")
        val old = runCatching { read(code) }.getOrNull()
        val was = if (old == null) null else keyFor(v, old)?.let { k -> try { runCatching { open(code, old, k) }.getOrNull() } finally { Arrays.fill(k, 0) } }
        // Its folder is only locked: this address is still that of a file in there.
        if (old != null && was == null && boxOf(v, old)?.isOpen == false) throw BoxLockedException()
        val path = e.box?.let { e.path.substring(it.path.length + 1) } ?: e.path
        if (was != null && was.blob == e.blob && was.path == path && was.size == e.size && was.modified == e.modified && (next.isEmpty() || was.next == next)) {
            File(notes, code).setLastModified(System.currentTimeMillis())
            return
        }
        // The folder's key before anything slow: it can be locked any moment.
        val k = noteKey(v, e.box) ?: throw BoxLockedException()
        val own = ownCode(v, e)
        val ownNext = if (next.isEmpty()) null else ownCode(v, Entry(next, false, e.path, 0, 0, 0, 0, null, box = e.box))
        val boxId = e.box?.let { hexToBytes(it.id) } ?: ByteArray(0)
        val pub: ByteArray
        val priv: ByteArray
        if (was != null && (old!!.boxId.contentEquals(boxId) || waits(code))) { pub = old.publicKey; priv = was.privateKey }
        else newKeys().let { pub = it.public.encoded; priv = it.private.encoded }
        val front = ByteArrayOutputStream()
        DataOutputStream(front).run { write(NOTE); writeByte(boxId.size); write(boxId); writeShort(pub.size); write(pub) }
        val body = ByteArrayOutputStream()
        DataOutputStream(body).run { writeShort(priv.size); write(priv); writeUTF(e.blob); writeUTF(path); writeLong(e.size); writeLong(e.modified); writeUTF(next) }
        // Its length must not tell how long the name is.
        val filled = body.toByteArray().let { it.copyOf((it.size / NOTE_STEP + 1) * NOTE_STEP) }
        val nonce = Rand.bytes(Gcm.NONCE)
        val bytes = try { front.toByteArray() + nonce + Gcm.seal(k, nonce, filled, sealedFor(code, front.toByteArray())) } finally { Arrays.fill(k, 0) }
        // The other addresses first: cut off in between, there is one too many, never one too few.
        same(own, code)
        if (ownNext != null) same(ownNext, code)
        write(code, bytes)
        sync(notes)
    }

    /** The file with the address [own], had it none yet, has the address [code]. */
    private fun same(own: String, code: String) {
        val to = SAME + code.toByteArray(Charsets.US_ASCII)
        val f = File(notes, own)
        // Never in the place of a note: that is the address of a newer version.
        if (own != code && !(f.isFile && f.length() != to.size.toLong()) && runCatching { f.readBytes() }.getOrNull()?.contentEquals(to) != true) write(own, to)
    }

    /** What the seal of the note of [code] also covers, so that no note can be put in the place of another. */
    private fun sealedFor(code: String, front: ByteArray) = front + code.toByteArray(Charsets.US_ASCII)

    /** The address [code] is not good for a save any more. */
    @Synchronized fun forget(code: String) { if (isCode(code)) File(notes, code).delete() }

    /** True when the address [code] is that of a file whose encrypted folder is not in [v] any more: nobody can open what is saved to it. */
    fun gone(v: Vault, code: String): Boolean = isCode(code) && runCatching { read(code).let { it.boxId.isNotEmpty() && boxOf(v, it) == null } }.getOrDefault(false)

    private fun write(name: String, bytes: ByteArray) {
        notes.mkdirs()
        val tmp = File(notes, TEMP + name)
        try {
            FileOutputStream(tmp).use { it.write(bytes); it.fd.sync() }
            if (!tmp.renameTo(File(notes, name))) throw IOException("Could not note the opened file")
        } catch (t: Throwable) {
            tmp.delete()
            throw t
        }
    }

    /** Which file of [v] the address [code] stands for; null when there is no note, or its folder is locked, or it is another vault's. */
    fun origin(v: Vault, code: String): Vault.Origin? {
        if (!isCode(code)) return null
        val n = runCatching { read(code) }.getOrNull() ?: return null
        val k = keyFor(v, n) ?: return null
        val s = try { runCatching { open(code, n, k) }.getOrNull() } finally { Arrays.fill(k, 0) } ?: return null
        return origin(v, n, s)
    }

    private fun origin(v: Vault, n: Note, s: Secret): Vault.Origin? {
        val box = boxOf(v, n)
        if (box == null && n.boxId.isNotEmpty()) return null // gone in this moment: never taken for a normal file
        return Vault.Origin(s.blob, if (box == null) s.path else childPath(box.path, s.path), s.size, s.modified, box, s.next)
    }

    private fun boxOf(v: Vault, n: Note): Box? = if (n.boxId.isEmpty()) null else bytesToHex(n.boxId).let { id -> v.boxes.list().firstOrNull { it.id == id } }

    /** The key a note is sealed with; null while its encrypted folder is locked, or gone. */
    private fun keyFor(v: Vault, n: Note): ByteArray? = if (n.boxId.isEmpty()) noteKey(v, null) else boxOf(v, n)?.let { noteKey(v, it) }

    private fun noteKey(v: Vault, box: Box?): ByteArray? {
        if (box == null) return hmac(v.keys.enc, NOTE_KEY)
        val k = try { v.boxes.take(box) } catch (x: BoxLockedException) { return null }
        return try { hmac(k.open, NOTE_KEY) } finally { k.wipe() }
    }

    private fun read(code: String): Note {
        val b = File(notes, code).takeIf { it.isFile && it.length() in 1..MAX_NOTE }?.readBytes() ?: throw IOException("No note")
        val d = DataInputStream(ByteArrayInputStream(b))
        fun take(n: Int) = ByteArray(n).also { d.readFully(it) }
        if (!take(NOTE.size).contentEquals(NOTE)) throw IOException("Not a note")
        val box = take(d.readUnsignedByte())
        val pub = take(d.readUnsignedShort())
        return Note(box, pub, b.copyOfRange(b.size - d.available(), b.size), b.copyOfRange(0, b.size - d.available()))
    }

    private fun open(code: String, n: Note, key: ByteArray): Secret {
        if (n.sealed.size < Gcm.NONCE + Gcm.TAG) throw IOException("Not a note")
        val d = DataInputStream(ByteArrayInputStream(Gcm.open(key, n.sealed.copyOfRange(0, Gcm.NONCE), n.sealed.copyOfRange(Gcm.NONCE, n.sealed.size), sealedFor(code, n.front))))
        val priv = ByteArray(d.readUnsignedShort()).also { d.readFully(it) }
        return Secret(priv, d.readUTF(), d.readUTF(), d.readLong(), d.readLong(), d.readUTF())
    }

    // ------------------------------------------------------------ saves that wait

    /** Keeps all [size] bytes of [input] for the file with the address [code]; it is on the disk, and was read back, when this returns. */
    fun put(code: String, input: InputStream, size: Long, time: Long, kind: Kind) {
        if (!isCode(code)) throw IOException("Not an address")
        val note = read(code)
        val once = newKeys()
        val stream = BoxFile.newStream()
        val front = ByteArrayOutputStream()
        DataOutputStream(front).run {
            write(LATE); writeByte(kind.ordinal); writeLong(time); writeLong(size)
            val p = once.public.encoded
            writeShort(p.size); write(p); write(stream)
        }
        val head = front.toByteArray()
        val key = lateKey(once.private, KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(note.publicKey)), stream, code, head)
        late.mkdirs()
        // Not found out by filling the disk to its last byte, and that again at each try.
        if (late.usableSpace < BoxFile.storedLength(size) + SPACE_MARGIN) throw NoSpaceException("Not enough free space")
        val tmp = File(late, TEMP + code)
        try {
            val crc = CRC32()
            var total = 0L
            FileOutputStream(tmp).use { out ->
                out.write(head.copyOf(BoxFile.HEAD))
                val sink = BoxFile.Writer(out, key, stream)
                val buf = ByteArray(Vault.BUF)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    crc.update(buf, 0, n)
                    sink.write(buf, 0, n)
                    total += n
                }
                Arrays.fill(buf, 0)
                sink.finish()
                out.fd.sync()
            }
            if (total != size) throw IOException("Only part of the file could be read")
            val back = CRC32()
            reader(tmp, key, stream, size).use { r ->
                val buf = ByteArray(Vault.BUF)
                var pos = 0L
                r.checkEmpty()
                while (pos < size) { val n = r.read(pos, buf, 0, buf.size); if (n <= 0) throw IOException("The stored copy is short"); back.update(buf, 0, n); pos += n }
                Arrays.fill(buf, 0)
            }
            if (back.value != crc.value) throw IOException("The stored copy did not match")
            // A whole one takes the place of an older one in one step; but not of one that whoever saved this may never have seen.
            if (kind == Kind.WHOLE) aside(code)
            if (!tmp.renameTo(if (kind == Kind.WHOLE) File(late, code + WHOLE) else besideSlot(code))) throw IOException("Could not keep the save")
        } catch (t: Throwable) {
            tmp.delete()
            throw t
        } finally {
            Arrays.fill(key, 0)
        }
        sync(late)
    }

    private fun besideSlot(code: String): File {
        var f = File(late, code + BESIDE)
        var n = 2
        while (f.exists()) f = File(late, "$code.${n++}$BESIDE")
        return f
    }

    /** The whole save of [code] that waits goes next to the file, if an app was given the older content since it was kept: that app can't have known of it. */
    private fun aside(code: String) {
        val f = File(late, code + SEEN)
        if (f.isFile && !f.renameTo(besideSlot(code))) throw IOException("Could not keep the save")
    }

    /** An app is given the content of the file from before the save of [code] that waits. */
    fun olderGiven(code: String) { File(late, code + WHOLE).let { if (it.isFile) it.renameTo(File(late, code + SEEN)) } }

    fun nothingWaits(): Boolean = late.list().isNullOrEmpty()

    /** The saves that wait, oldest first. */
    fun waiting(): List<Late> = late.listFiles().orEmpty().mapNotNull { f ->
        val code = f.name.substringBefore('.')
        if (!isCode(code) || !(f.name.endsWith(WHOLE) || f.name.endsWith(SEEN) || f.name.endsWith(BESIDE))) return@mapNotNull null
        val h = runCatching { head(f) }.getOrNull()
        Late(code, f.name.endsWith(BESIDE), h?.time ?: 0, h?.size ?: 0, f)
    }.sortedBy { it.time }

    /** True when any save of [code] waits. */
    fun waits(code: String) = late.list().orEmpty().any { it.startsWith("$code.") }

    /** The whole save of [code] that waits, or null. */
    fun waiting(code: String): Late? =
        if (isCode(code) && (File(late, code + WHOLE).isFile || File(late, code + SEEN).isFile)) waiting().firstOrNull { it.code == code && !it.beside } else null

    /**
     * Stores a whole save in the place of the file with the address [code] in the open vault [v]; [input] may be asked for more than once. In this
     * order, so that cut off (or locked) anywhere the address leads to the newest version there is: the name of the new version is noted;
     * it is on the disk and checked; an older save that still waited goes ([older]), or it would take the place of this one later; the vault
     * shows the new version; the old one goes; the note is that of the new version.
     */
    fun store(v: Vault, code: String, size: Long, time: Long, older: Boolean = true, input: () -> InputStream): Entry {
        fun drop() { if (older) { aside(code); File(late, code + WHOLE).delete() } }
        for (i in 1..9) {
            val name = v.newBlobName()
            // Not while Vault stores the file anew somewhere else, and notes that.
            var there = false
            val o = synchronized(v.opLock) {
                (origin(v, code) ?: throw BoxLockedException()).also { o ->
                    val now = v.find(o)
                    there = now != null
                    note(v, code, now ?: Entry(o.blob, false, o.path, o.size, o.modified, 0, 0, null, box = o.box), name)
                }
            }
            val e = try { v.save(o, input(), size, time, name, there) { drop() } } catch (x: Vault.ElsewhereException) { continue }
            drop()
            // If it can't be: the name noted before leads there as well. Not when Vault stored it anew somewhere else since, and noted that.
            runCatching { synchronized(v.opLock) { if (origin(v, code)?.let { v.find(it) }?.blob == e.blob) note(v, code, e) } }
            return e
        }
        throw IOException("The file is moved again and again")
    }

    /**
     * Puts the saves that wait into the open vault [v]: all that can be opened now and that [wanted] says. A whole save takes the place of the
     * file it belongs to; any other goes next to it. What can't go in now (its encrypted folder is locked, no room) waits on.
     */
    fun deliver(v: Vault, wanted: (Late) -> Boolean = { true }, failed: (Late, Throwable) -> Unit = { _, _ -> }): List<Delivered> {
        val out = ArrayList<Delivered>()
        for (l in waiting()) {
            if (!wanted(l)) continue
            val n = runCatching { read(l.code) }.getOrNull() ?: continue
            val k = keyFor(v, n) ?: continue
            val s = try { runCatching { open(l.code, n, k) }.getOrNull() } finally { Arrays.fill(k, 0) } ?: continue
            val o = origin(v, n, s) ?: continue
            val name = (v.find(o)?.path ?: o.path).substringAfterLast('/')
            val done = try {
                v.needRoom(l.file.length(), name) // before a long read for nothing
                // Read as a whole first: only what is wrong with the save itself makes it a damaged one, never trouble with the vault.
                val opened = try { check(l, s) } catch (x: DamagedException) { null }
                opened?.let { into(v, l, o, it) }
            } catch (x: BoxLockedException) {
                continue
            } catch (x: CancelledException) {
                continue
            } catch (x: Throwable) {
                failed(l, x)
                continue
            }
            // Cut off here, the save is found in its place the next time (see [into]).
            if (l.file.delete()) sync(late)
            out.add(Delivered(l.code, l.beside, l.time, done?.name ?: name, done))
        }
        return out
    }

    /** The head of [l] with the key of its content, after all of it was read and every seal was right. */
    private fun check(l: Late, s: Secret): Pair<Head, ByteArray> {
        val h = head(l.file)
        if (!l.beside && h.kind != Kind.WHOLE) throw DamagedException()
        val f = KeyFactory.getInstance("EC")
        val key = try {
            lateKey(f.generatePrivate(PKCS8EncodedKeySpec(s.privateKey)), f.generatePublic(X509EncodedKeySpec(h.publicKey)), h.stream, l.code, h.bytes)
        } catch (x: java.security.GeneralSecurityException) { throw DamagedException() }
        reader(l.file, key, h.stream, h.size).use { r ->
            val buf = ByteArray(Vault.BUF)
            var pos = 0L
            r.checkEmpty()
            while (pos < h.size) { val n = r.read(pos, buf, 0, buf.size); if (n <= 0) throw DamagedException(); pos += n }
            Arrays.fill(buf, 0)
        }
        return h to key
    }

    private fun into(v: Vault, l: Late, o: Vault.Origin, opened: Pair<Head, ByteArray>): Entry {
        val (h, key) = opened
        try {
            // Vault was killed after this save went in, before it was removed here.
            v.children(parentOf(v.find(o)?.path ?: o.path)).firstOrNull { !it.isDir && it.box === o.box && it.size == h.size && it.modified == h.time }?.let { return it }
            return reader(l.file, key, h.stream, h.size).use { r ->
                if (l.beside) v.saveBeside(o, r.inputStream(), h.size, h.time, h.kind == Kind.UNFINISHED)
                else store(v, l.code, h.size, h.time, older = false) { r.inputStream() }
            }
        } finally {
            Arrays.fill(key, 0)
        }
    }

    private class Head(val kind: Kind, val time: Long, val size: Long, val publicKey: ByteArray, val stream: ByteArray, val bytes: ByteArray)

    private fun head(f: File): Head {
        val b = ByteArray(BoxFile.HEAD)
        try { DataInputStream(f.inputStream()).use { it.readFully(b) } } catch (x: java.io.EOFException) { throw DamagedException() }
        try {
            val d = DataInputStream(ByteArrayInputStream(b))
            fun take(n: Int) = ByteArray(n).also { d.readFully(it) }
            if (!take(LATE.size).contentEquals(LATE)) throw DamagedException()
            val kind = Kind.values().getOrNull(d.readUnsignedByte()) ?: throw DamagedException()
            val time = d.readLong()
            val size = d.readLong()
            val pub = take(d.readUnsignedShort())
            val stream = take(BoxFile.STREAM)
            if (size < 0) throw DamagedException()
            return Head(kind, time, size, pub, stream, b.copyOfRange(0, b.size - d.available()))
        } catch (x: java.io.EOFException) {
            throw DamagedException()
        }
    }

    private fun reader(f: File, key: ByteArray, stream: ByteArray, size: Long): BoxReader {
        val raf = PathFile(RandomAccessFile(f, "r"))
        try {
            if (raf.length != BoxFile.storedLength(size)) throw DamagedException()
            return BoxReader(raf, key, stream, size) { true }
        } catch (t: Throwable) {
            raf.close()
            throw t
        }
    }

    // ------------------------------------------------------------ saves under way

    /** The mark for something an app writes to the file with the address [code], until it is stored: to be deleted then. */
    fun begin(code: String): File = File(going.apply { mkdirs() }, "$code-$run-${number.incrementAndGet()}").also { runCatching { it.createNewFile() } }

    /** The addresses something was being written to when an earlier run of Vault was ended. */
    fun cutOff(): Set<String> = going.list().orEmpty().filter { it.split('-').getOrNull(1) != run }.mapTo(HashSet()) { it.substringBefore('-') }

    /** That of [code] is told. */
    fun cutOffTold(code: String) { for (f in going.listFiles().orEmpty()) if (f.name.startsWith("$code-") && f.name.split('-').getOrNull(1) != run) f.delete() }

    // ------------------------------------------------------------ upkeep

    /**
     * Removes what is of no use any more: half-written files, notes of files not opened for [NOTE_AGE_MS] (or beyond the newest
     * [MAX_NOTES]), and saves nobody can ever open because their note is gone. A save with a note always waits. At the start of the app only.
     */
    @Synchronized fun tidy(now: Long = System.currentTimeMillis()) {
        for (d in listOf(notes, late)) for (f in d.listFiles().orEmpty()) if (f.name.startsWith(TEMP)) f.delete()
        for (f in late.listFiles().orEmpty()) if (!has(f.name.substringBefore('.'))) f.delete()
        for (c in cutOff()) if (!has(c)) cutOffTold(c)
        val wanted = late.listFiles().orEmpty().mapTo(HashSet()) { it.name.substringBefore('.') } + cutOff()
        val (names, all) = notes.listFiles().orEmpty().partition { it.length() == (SAME.size + 24).toLong() }
        all.filter { it.name !in wanted }.sortedByDescending { it.lastModified() }
            .forEachIndexed { i, f -> if (i >= MAX_NOTES || now - f.lastModified() > NOTE_AGE_MS) f.delete() }
        // Of the second addresses only the newest of each file is ever asked for, or the one before when the newest version never got in.
        names.groupBy { f -> runCatching { String(f.readBytes(), SAME.size, 24, Charsets.US_ASCII) }.getOrDefault("") }.forEach { (code, l) ->
            for (f in l.sortedByDescending { it.lastModified() }.drop(if (has(code)) 2 else 0)) f.delete()
        }
    }

    private fun sync(d: File) { runCatching { FileChannel.open(d.toPath(), StandardOpenOption.READ).use { it.force(true) } } }

    companion object {
        private val NOTE = "VSAVENT1".toByteArray()
        private val LATE = "VSAVELT1".toByteArray()
        private val SAME = "VSAVESM1".toByteArray()
        private const val NOTE_KEY = "vault-save-note"
        private const val TEMP = ".t-"
        private const val WHOLE = ".f"
        private const val SEEN = ".s"
        private const val BESIDE = ".u"
        private const val MAX_NOTE = 64 * 1024L
        private const val NOTE_STEP = 1024
        private const val SPACE_MARGIN = 1L shl 20
        private const val MAX_NOTES = 200
        private const val NOTE_AGE_MS = 30L * 24 * 3600 * 1000
        private val CODE = Regex("[0-9a-f]{24}")

        fun isCode(s: String) = CODE.matches(s)

        private fun newKeys() = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()

        /** The key of one save: what the two key pairs have in common, bound to the address and to everything said in front of the content. */
        private fun lateKey(own: PrivateKey, other: PublicKey, stream: ByteArray, code: String, head: ByteArray): ByteArray {
            val shared = KeyAgreement.getInstance("ECDH").run { init(own); doPhase(other, true); generateSecret() }
            return try { hkdf(shared, stream, "vault-late:$code:".toByteArray() + head) } finally { Arrays.fill(shared, 0) }
        }
    }
}
