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
 *  - late/<code>.f and .u, a whole or an unfinished save, encrypted with the note's public key. Vault itself can't read it before
 *    the PIN (the folder's password) was typed. The content is laid out as in an encrypted folder (BoxFile), each part checked by its seal.
 * Only the newest save of a file waits. Nothing here is the only copy of anything else: the version in the vault stays until a save is in.
 * [put], [superseded] and [deliver] are for one thread at a time: the caller sees to that. The rest is safe from any thread.
 */
class SaveBox(dir: File) {
    private val notes = File(dir, "open")
    private val late = File(dir, "late")

    /** A save that waits. [box]: the id of the encrypted folder it is for. */
    class Late(val code: String, val unfinished: Boolean, val time: Long, val size: Long, internal val file: File)

    /** What became of a save that waited: it is [stored] now, or it was [damaged] and is gone. */
    class Delivered(val code: String, val unfinished: Boolean, val name: String, val stored: Entry?) {
        val damaged: Boolean get() = stored == null
    }

    private class Note(val boxId: ByteArray, val publicKey: ByteArray, val sealed: ByteArray, val front: ByteArray)
    private class Secret(val privateKey: ByteArray, val blob: String, val path: String, val size: Long, val modified: Long)

    // ------------------------------------------------------------ notes

    /** True when the address [code] was given out for changing a file. */
    fun has(code: String): Boolean = isCode(code) && File(notes, code).isFile

    /** True when the file with the address [code] is one of an encrypted folder. */
    fun encrypted(code: String): Boolean = isCode(code) && runCatching { read(code).boxId.isNotEmpty() }.getOrDefault(false)

    /** The code of the address for [e]: made with the vault's key (in an encrypted folder with that folder's own), always the same for a file. */
    fun codeFor(v: Vault, e: Entry): String {
        val own = ownCode(v, e)
        return runCatching { File(notes, own).takeIf { it.isFile && it.length() == (SAME.size + own.length).toLong() }?.readBytes() }.getOrNull()
            ?.takeIf { it.copyOf(SAME.size).contentEquals(SAME) }?.let { String(it, SAME.size, own.length, Charsets.US_ASCII) }?.takeIf { has(it) } ?: own
    }

    private fun ownCode(v: Vault, e: Entry): String =
        bytesToHex(if (e.box != null) v.boxes.openCode(e) else hmac(v.keys.enc, "vault-open:" + (e.blob ?: e.path))).take(24)

    /** Notes which file of [v] the address [code] stands for, now and after each change; its key stays the same, so that a save that waits can still be opened. */
    @Synchronized fun note(v: Vault, code: String, e: Entry) {
        if (!isCode(code) || e.blob == null) throw IOException("Not a file")
        val old = runCatching { read(code) }.getOrNull()
        val was = if (old == null) null else keyFor(v, old)?.let { k -> try { runCatching { open(old, k) }.getOrNull() } finally { Arrays.fill(k, 0) } }
        val path = e.box?.let { e.path.substring(it.path.length + 1) } ?: e.path
        if (was != null && was.blob == e.blob && was.path == path && was.size == e.size && was.modified == e.modified) {
            File(notes, code).setLastModified(System.currentTimeMillis())
            return
        }
        val boxId = e.box?.let { hexToBytes(it.id) } ?: ByteArray(0)
        val pub: ByteArray
        val priv: ByteArray
        if (was != null && old!!.boxId.contentEquals(boxId)) { pub = old.publicKey; priv = was.privateKey }
        else newKeys().let { pub = it.public.encoded; priv = it.private.encoded }
        val front = ByteArrayOutputStream()
        DataOutputStream(front).run { write(NOTE); writeByte(boxId.size); write(boxId); writeShort(pub.size); write(pub) }
        val body = ByteArrayOutputStream()
        DataOutputStream(body).run { writeShort(priv.size); write(priv); writeUTF(e.blob); writeUTF(path); writeLong(e.size); writeLong(e.modified) }
        val k = noteKey(v, e.box) ?: throw BoxLockedException()
        val nonce = Rand.bytes(Gcm.NONCE)
        val bytes = try { front.toByteArray() + nonce + Gcm.seal(k, nonce, body.toByteArray(), front.toByteArray()) } finally { Arrays.fill(k, 0) }
        write(code, bytes)
        val own = ownCode(v, e)
        if (own != code) write(own, SAME + code.toByteArray(Charsets.US_ASCII))
        sync(notes)
    }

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
        val s = try { runCatching { open(n, k) }.getOrNull() } finally { Arrays.fill(k, 0) } ?: return null
        return origin(v, n, s)
    }

    private fun origin(v: Vault, n: Note, s: Secret): Vault.Origin {
        val box = boxOf(v, n)
        return Vault.Origin(s.blob, if (box == null) s.path else childPath(box.path, s.path), s.size, s.modified, box)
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

    private fun open(n: Note, key: ByteArray): Secret {
        if (n.sealed.size < Gcm.NONCE + Gcm.TAG) throw IOException("Not a note")
        val d = DataInputStream(ByteArrayInputStream(Gcm.open(key, n.sealed.copyOfRange(0, Gcm.NONCE), n.sealed.copyOfRange(Gcm.NONCE, n.sealed.size), n.front)))
        val priv = ByteArray(d.readUnsignedShort()).also { d.readFully(it) }
        return Secret(priv, d.readUTF(), d.readUTF(), d.readLong(), d.readLong())
    }

    // ------------------------------------------------------------ saves that wait

    /** Keeps all [size] bytes of [input] for the file with the address [code]; it is on the disk, and was read back, when this returns. */
    fun put(code: String, input: InputStream, size: Long, time: Long, unfinished: Boolean) {
        if (!isCode(code)) throw IOException("Not an address")
        val note = read(code)
        val once = newKeys()
        val stream = BoxFile.newStream()
        val front = ByteArrayOutputStream()
        DataOutputStream(front).run {
            write(LATE); writeByte(if (unfinished) 1 else 0); writeLong(time); writeLong(size)
            val p = once.public.encoded
            writeShort(p.size); write(p); write(stream)
        }
        val head = front.toByteArray()
        val key = lateKey(once.private, KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(note.publicKey)), stream, code, head)
        late.mkdirs()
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
            // Takes the place of an older save of the same file, in one step.
            if (!tmp.renameTo(File(late, code + if (unfinished) UNFINISHED else FINISHED))) throw IOException("Could not keep the save")
        } catch (t: Throwable) {
            tmp.delete()
            throw t
        } finally {
            Arrays.fill(key, 0)
        }
        sync(late)
    }

    fun nothingWaits(): Boolean = late.list().isNullOrEmpty()

    /** The saves that wait, oldest first. */
    fun waiting(): List<Late> = late.listFiles().orEmpty().mapNotNull { f ->
        val code = f.name.substringBeforeLast('.')
        if (!isCode(code) || !(f.name.endsWith(FINISHED) || f.name.endsWith(UNFINISHED))) return@mapNotNull null
        val h = runCatching { head(f) }.getOrNull()
        Late(code, f.name.endsWith(UNFINISHED), h?.time ?: 0, h?.size ?: 0, f)
    }.sortedBy { it.time }

    /** The whole save of [code] that waits, or null. */
    fun waiting(code: String): Late? = if (isCode(code) && File(late, code + FINISHED).isFile) waiting().firstOrNull { it.code == code && !it.unfinished } else null

    /** A newer save of [code] is in the vault: the older one that waited is not wanted any more. */
    fun superseded(code: String) { if (isCode(code)) File(late, code + FINISHED).delete() }

    /**
     * Puts the saves that wait into the open vault [v]: all that can be opened now. A whole save takes the place of the file it
     * belongs to; an unfinished one goes next to it. What can't go in now (its encrypted folder is locked, no room) waits on.
     */
    fun deliver(v: Vault, failed: (Late, Throwable) -> Unit = { _, _ -> }): List<Delivered> {
        val out = ArrayList<Delivered>()
        for (l in waiting()) {
            val n = runCatching { read(l.code) }.getOrNull() ?: continue
            val k = keyFor(v, n) ?: continue
            val s = try { runCatching { open(n, k) }.getOrNull() } finally { Arrays.fill(k, 0) } ?: continue
            val o = origin(v, n, s)
            val name = (v.find(o)?.path ?: o.path).substringAfterLast('/')
            val done = try {
                // Read as a whole first: only what is wrong with the save itself makes it a damaged one, never trouble with the vault.
                val opened = try { check(l, s) } catch (x: DamagedException) { null }
                opened?.let { store(v, l, o, it) }
            } catch (x: BoxLockedException) {
                continue
            } catch (x: CancelledException) {
                continue
            } catch (x: Throwable) {
                failed(l, x)
                continue
            }
            // Cut off between these: the save is found in its place the next time (see [store]), and only this is done again.
            if (done != null && !l.unfinished) runCatching { note(v, l.code, done) }
            if (l.file.delete()) sync(late)
            out.add(Delivered(l.code, l.unfinished, done?.name ?: name, done))
        }
        return out
    }

    /** The head of [l] with the key of its content, after all of it was read and every seal was right. */
    private fun check(l: Late, s: Secret): Pair<Head, ByteArray> {
        val h = head(l.file)
        if (h.unfinished != l.unfinished) throw DamagedException()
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

    private fun store(v: Vault, l: Late, o: Vault.Origin, opened: Pair<Head, ByteArray>): Entry {
        val (h, key) = opened
        try {
            // Vault was killed after this save went in, before it was removed here.
            v.children(parentOf(v.find(o)?.path ?: o.path)).firstOrNull { !it.isDir && it.box === o.box && it.size == h.size && it.modified == h.time }?.let { return it }
            return reader(l.file, key, h.stream, h.size).use { r ->
                if (l.unfinished) v.saveBeside(o, r.inputStream(), h.size, h.time) else v.save(o, r.inputStream(), h.size, h.time)
            }
        } finally {
            Arrays.fill(key, 0)
        }
    }

    private class Head(val unfinished: Boolean, val time: Long, val size: Long, val publicKey: ByteArray, val stream: ByteArray, val bytes: ByteArray)

    private fun head(f: File): Head {
        val b = ByteArray(BoxFile.HEAD)
        try { DataInputStream(f.inputStream()).use { it.readFully(b) } } catch (x: java.io.EOFException) { throw DamagedException() }
        try {
            val d = DataInputStream(ByteArrayInputStream(b))
            fun take(n: Int) = ByteArray(n).also { d.readFully(it) }
            if (!take(LATE.size).contentEquals(LATE)) throw DamagedException()
            val unfinished = d.readByte().toInt() != 0
            val time = d.readLong()
            val size = d.readLong()
            val pub = take(d.readUnsignedShort())
            val stream = take(BoxFile.STREAM)
            if (size < 0) throw DamagedException()
            return Head(unfinished, time, size, pub, stream, b.copyOfRange(0, b.size - d.available()))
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

    // ------------------------------------------------------------ upkeep

    /**
     * Removes what is of no use any more: half-written files, notes of files not opened for [NOTE_AGE_MS] (or beyond the newest
     * [MAX_NOTES]), and saves nobody can ever open because their note is gone. A save with a note always waits. At the start of the app only.
     */
    @Synchronized fun tidy(now: Long = System.currentTimeMillis()) {
        for (d in listOf(notes, late)) for (f in d.listFiles().orEmpty()) if (f.name.startsWith(TEMP)) f.delete()
        for (f in late.listFiles().orEmpty()) if (!has(f.name.substringBeforeLast('.'))) f.delete()
        val wanted = late.listFiles().orEmpty().mapTo(HashSet()) { it.name.substringBeforeLast('.') }
        val (names, all) = notes.listFiles().orEmpty().partition { it.length() == (SAME.size + 24).toLong() }
        all.filter { it.name !in wanted }.sortedByDescending { it.lastModified() }
            .forEachIndexed { i, f -> if (i >= MAX_NOTES || now - f.lastModified() > NOTE_AGE_MS) f.delete() }
        // Of the second addresses only the newest of each file is ever asked for.
        names.groupBy { f -> runCatching { String(f.readBytes(), SAME.size, 24, Charsets.US_ASCII) }.getOrDefault("") }.forEach { (code, l) ->
            val keep = if (has(code)) l.maxByOrNull { it.lastModified() } else null
            for (f in l) if (f !== keep) f.delete()
        }
    }

    private fun sync(d: File) { runCatching { FileChannel.open(d.toPath(), StandardOpenOption.READ).use { it.force(true) } } }

    companion object {
        private val NOTE = "VSAVENT1".toByteArray()
        private val LATE = "VSAVELT1".toByteArray()
        private val SAME = "VSAVESM1".toByteArray()
        private const val NOTE_KEY = "vault-save-note"
        private const val TEMP = ".t-"
        private const val FINISHED = ".f"
        private const val UNFINISHED = ".u"
        private const val MAX_NOTE = 64 * 1024L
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
