package com.tjshea.vault.core

import java.io.IOException
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.text.Normalizer
import java.util.Arrays
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/*
 * Encrypted folders ("boxes", 1.3.0): what is on the disk. The design, why it is so and what it withstands:
 * research/ENCRYPTED_FOLDERS_2026-12-28.md. tools/recover_vault.py must stay in step with it.
 *
 * password --scrypt--> KEK --opens--> the box's own random key (in its record) --HKDF--> keys for contents and names
 */

private const val GCM = "AES/GCM/NoPadding"

/** The bytes that go into the slow step for a typed password: the same on every keyboard and computer (NFC, UTF-8). */
fun passwordBytes(p: CharArray): ByteArray {
    val bb = Charsets.UTF_8.encode(CharBuffer.wrap(Normalizer.normalize(CharBuffer.wrap(p), Normalizer.Form.NFC)))
    val out = ByteArray(bb.remaining())
    bb.get(out)
    if (bb.hasArray()) Arrays.fill(bb.array(), 0)
    return out
}

/** The subkeys of an open box. Whoever works with them takes a copy ([copy]) and wipes it when done. */
class BoxKeys private constructor(val content: ByteArray, val names: ByteArray, val open: ByteArray) {
    companion object {
        fun of(boxKey: ByteArray) = BoxKeys(
            hkdf(boxKey, ByteArray(0), "vault-box-4 content".toByteArray()),
            hkdf(boxKey, ByteArray(0), "vault-box-4 names".toByteArray()),
            hkdf(boxKey, ByteArray(0), "vault-box-4 open".toByteArray()),
        )
    }
    fun copy() = BoxKeys(content.copyOf(), names.copyOf(), open.copyOf())
    fun wipe() { Arrays.fill(content, 0); Arrays.fill(names, 0); Arrays.fill(open, 0) }
}

/** The settings of the slow step that turns a password into a key, kept in the record so that they can be raised one day. */
class Kdf(val log2N: Int, val r: Int, val p: Int, val salt: ByteArray) {
    companion object {
        const val SCRYPT = 1
        /** 32 MB and three passes: one of the settings OWASP lists for scrypt. */
        fun fresh() = if (quickForTests) Kdf(4, 8, 1, Rand.bytes(32)) else Kdf(15, 8, 3, Rand.bytes(32))
        /** Only the JVM tests set this: they open thousands of folders. */
        internal var quickForTests = false
    }
    val sane: Boolean get() = log2N in (if (quickForTests) 4 else 14)..17 && r == 8 && p in 1..16
    fun derive(password: ByteArray, stop: () -> Boolean): ByteArray = Scrypt.derive(password, salt, 1 shl log2N, r, p, 32, stop)
}

/**
 * The record of a box: its key, locked with the password, and where the box is in the vault. A stored file of its own
 * ([SIZE] bytes), three copies of it, never changed in place: a change writes new ones with the next [generation].
 */
class BoxRecord(val id: ByteArray, val generation: Long, val state: Int, val kdf: Kdf, val wrapNonce: ByteArray, val wrapped: ByteArray, val path: String) {
    companion object {
        const val SIZE = 4096
        const val COPIES = 3
        const val NORMAL = 0
        const val TURNING_OFF = 2
        const val RETIRED = 3
        private const val AAD_END = 28
        private const val BODY = SIZE - 40 - Gcm.TAG
        private val MAGIC = "TJVCKEY4".toByteArray()

        fun looksLike(b: ByteArray): Boolean = b.size >= 8 && (0 until 8).all { b[it] == MAGIC[it] }

        private fun outerKey(vaultKey: ByteArray) = hmac(vaultKey, "vault-box-record")

        private fun wrapAad(id: ByteArray, k: Kdf): ByteArray =
            "vault-box-4 key".toByteArray() + id + byteArrayOf(Kdf.SCRYPT.toByte(), k.log2N.toByte(), k.r.toByte(), k.p.toByte()) + k.salt

        /** A new record for a new box at [path], its random key locked with [password]; the caller wipes the key it gets back. */
        fun create(path: String, password: ByteArray, stop: () -> Boolean = { false }): Pair<BoxRecord, ByteArray> {
            val id = Rand.bytes(16)
            val key = Rand.bytes(32)
            return lock(id, 1, path, key, password, stop) to key
        }

        /** The record that locks [key] with [password]. */
        fun lock(id: ByteArray, generation: Long, path: String, key: ByteArray, password: ByteArray, stop: () -> Boolean = { false }): BoxRecord {
            val kdf = Kdf.fresh()
            val kek = kdf.derive(password, stop)
            try {
                val nonce = Rand.bytes(Gcm.NONCE)
                return BoxRecord(id, generation, NORMAL, kdf, nonce, Gcm.seal(kek, nonce, key, wrapAad(id, kdf)), path)
            } finally {
                Arrays.fill(kek, 0)
            }
        }

        /** Throws when [b] is not a whole record of the vault with [vaultKey]. */
        fun parse(b: ByteArray, vaultKey: ByteArray, vaultSalt: ByteArray): BoxRecord {
            if (b.size != SIZE || !looksLike(b) || b[8].toInt() != 1) throw IOException("Not a key record")
            if (!b.copyOfRange(12, AAD_END).contentEquals(vaultSalt)) throw IOException("A key record of another vault")
            val body = Gcm.open(outerKey(vaultKey), b.copyOfRange(AAD_END, 40), b.copyOfRange(40, SIZE), b.copyOfRange(0, AAD_END))
            val r = ByteBuffer.wrap(body)
            fun take(n: Int) = ByteArray(n).also { r.get(it) }
            val id = take(16)
            val generation = r.long
            val state = r.get().toInt()
            val kind = r.get().toInt()
            val n2 = r.get().toInt(); val rr = r.get().toInt(); val pp = r.get().toInt()
            val kdf = Kdf(n2, rr, pp, take(32))
            val nonce = take(Gcm.NONCE)
            val wrapped = take(32 + Gcm.TAG)
            val n = r.short.toInt() and 0xffff
            if (kind != Kdf.SCRYPT || !kdf.sane || n > BlobHeader.MAX_PATH_BYTES) throw IOException("A key record this version does not know")
            return BoxRecord(id, generation, state, kdf, nonce, wrapped, String(take(n), Charsets.UTF_8))
        }
    }

    val hexId: String = bytesToHex(id)

    fun with(generation: Long, state: Int = this.state, path: String = this.path) = BoxRecord(id, generation, state, kdf, wrapNonce, wrapped, path)

    /** True when [o] locks the same key with the same password step. */
    fun sameLock(o: BoxRecord) = id.contentEquals(o.id) && kdf.salt.contentEquals(o.kdf.salt) && wrapped.contentEquals(o.wrapped) && wrapNonce.contentEquals(o.wrapNonce)

    fun sameAs(o: BoxRecord) = sameLock(o) && generation == o.generation && state == o.state && path == o.path

    /** One copy as it is stored; every call has a nonce of its own. */
    fun bytes(vaultKey: ByteArray, vaultSalt: ByteArray): ByteArray {
        val p = path.toByteArray(Charsets.UTF_8)
        if (p.size > BlobHeader.MAX_PATH_BYTES) throw IOException("The name or folder path is too long")
        val body = ByteBuffer.allocate(BODY)
        body.put(id).putLong(generation).put(state.toByte()).put(Kdf.SCRYPT.toByte())
        body.put(kdf.log2N.toByte()).put(kdf.r.toByte()).put(kdf.p.toByte()).put(kdf.salt).put(wrapNonce).put(wrapped)
        body.putShort(p.size.toShort()).put(p)
        val b = ByteArray(SIZE)
        MAGIC.copyInto(b)
        b[8] = 1
        vaultSalt.copyInto(b, 12)
        val nonce = Rand.bytes(Gcm.NONCE)
        nonce.copyInto(b, AAD_END)
        Gcm.seal(outerKey(vaultKey), nonce, body.array(), b.copyOfRange(0, AAD_END)).copyInto(b, 40)
        return b
    }

    /** The box's key when [password] is right, null when it is not (the record itself was whole: [parse] saw to that). */
    fun unlock(password: ByteArray, stop: () -> Boolean = { false }): ByteArray? {
        val kek = kdf.derive(password, stop)
        try {
            return Gcm.open(kek, wrapNonce, wrapped, wrapAad(id, kdf))
        } catch (e: AEADBadTagException) {
            return null
        } finally {
            Arrays.fill(kek, 0)
        }
    }
}

/** What a name slot of a box's stored file says. */
class BoxName(val seq: Long, val isDir: Boolean, val modified: Long, val length: Long, val rel: String)

/**
 * A stored file of a box (format v4): three header blocks of [BLOCK] bytes, then the content in segments of [SEG] bytes.
 * The content is Google Tink's AES-GCM-HKDF streaming format to the byte (segments of 64 KB, first segment offset
 * [HEAD] - [STREAM]); each segment has its own seal, so any place can be read alone and any change is noticed.
 * Blocks 0 and 1 hold the sealed name (a rename writes the older of the two), block 2 is written once.
 */
object BoxFile {
    const val BLOCK = 4096
    const val BLOCKS = 3
    const val HEAD = BLOCK * BLOCKS
    const val SEG = 65536
    const val TAG = Gcm.TAG
    /** Tink's own header: its length, 32 bytes of salt, 7 bytes the nonces begin with. */
    const val STREAM = 40
    private const val ROUTE_NONCE = 28
    private const val COMMON = 72
    private const val SLOT = 1976
    private const val STREAM_AT = BLOCK - STREAM
    private const val SLOT_BODY = SLOT - Gcm.NONCE - TAG
    private const val FIRST = SEG - HEAD - TAG
    private const val NEXT = SEG - TAG
    private val MAGIC = "TJVCRYP4".toByteArray()

    fun looksLike(b: ByteArray): Boolean = b.size >= 8 && (0 until 8).all { b[it] == MAGIC[it] }

    // ------------------------------------------------------------ sizes

    /** How long the stored file for [length] bytes of content is. */
    fun storedLength(length: Long): Long {
        val segments = if (length <= FIRST) 1 else 1 + (length - FIRST + NEXT - 1) / NEXT
        return HEAD + length + segments * TAG
    }

    /** How long the content of a stored file of [stored] bytes is, or -1 when no whole one has that length. */
    fun contentLength(stored: Long): Long {
        val c = stored - HEAD
        if (c < TAG) return -1
        if (c <= FIRST + TAG) return c - TAG
        val rest = c - (FIRST + TAG)
        val full = rest / SEG
        val tail = rest % SEG
        if (tail in 1..TAG.toLong()) return -1
        return FIRST + full * NEXT + if (tail > 0) tail - TAG else 0
    }

    // ------------------------------------------------------------ header blocks

    fun newStream(): ByteArray = ByteArray(STREAM).also { it[0] = STREAM.toByte(); Rand.bytes(STREAM - 1).copyInto(it, 1) }

    /** The key a file's contents are sealed with: its own, from the box's key and the salt in [stream]. */
    fun contentKey(k: BoxKeys, boxId: ByteArray, stream: ByteArray): ByteArray =
        hkdf(k.content, stream.copyOfRange(1, 33), "vault-box-4".toByteArray() + boxId)

    /** The whole header of a new file: the name in block 0; block 1's slot is empty until the first rename. */
    fun header(vaultKey: ByteArray, vaultSalt: ByteArray, boxId: ByteArray, k: BoxKeys, stream: ByteArray, name: BoxName): ByteArray {
        val common = ByteArray(COMMON)
        MAGIC.copyInto(common)
        common[8] = 4
        vaultSalt.copyInto(common, 12)
        val nonce = Rand.bytes(Gcm.NONCE)
        nonce.copyInto(common, ROUTE_NONCE)
        Gcm.seal(hmac(vaultKey, "vault-box-route"), nonce, boxId, common.copyOfRange(0, ROUTE_NONCE) + stream).copyInto(common, ROUTE_NONCE + Gcm.NONCE)
        val h = ByteArray(HEAD)
        for (i in 0 until BLOCKS) { common.copyInto(h, i * BLOCK); stream.copyInto(h, i * BLOCK + STREAM_AT) }
        slot(h, 0, k, name).copyInto(h, COMMON)
        return h
    }

    private fun slotAad(h: ByteArray, block: Int): ByteArray {
        val at = block * BLOCK
        return h.copyOfRange(at, at + COMMON) + block.toByte() + h.copyOfRange(at + STREAM_AT, at + BLOCK)
    }

    private fun slot(h: ByteArray, block: Int, k: BoxKeys, n: BoxName): ByteArray {
        val p = n.rel.toByteArray(Charsets.UTF_8)
        if (p.size > BlobHeader.MAX_PATH_BYTES) throw IOException("The name or folder path is too long")
        val body = ByteBuffer.allocate(SLOT_BODY)
        body.putLong(n.seq).put(if (n.isDir) 1 else 0).putLong(n.modified).putLong(n.length).putShort(p.size.toShort()).put(p)
        val nonce = Rand.bytes(Gcm.NONCE)
        return nonce + Gcm.seal(k.names, nonce, body.array(), slotAad(h, block))
    }

    /** The box a block belongs to, or null when this block says nothing (damaged, or not of this vault). [b] holds the block at [at]. */
    fun route(b: ByteArray, at: Int, routeKey: ByteArray, vaultSalt: ByteArray): ByteArray? {
        if (b.size < at + BLOCK) return null
        for (i in 0 until 8) if (b[at + i] != MAGIC[i]) return null
        if (b[at + 8].toInt() != 4 || !b.copyOfRange(at + 12, at + ROUTE_NONCE).contentEquals(vaultSalt)) return null
        val aad = b.copyOfRange(at, at + ROUTE_NONCE) + b.copyOfRange(at + STREAM_AT, at + BLOCK)
        return runCatching { Gcm.open(routeKey, b.copyOfRange(at + ROUTE_NONCE, at + 40), b.copyOfRange(at + 40, at + COMMON), aad) }.getOrNull()
    }

    fun routeKey(vaultKey: ByteArray): ByteArray = hmac(vaultKey, "vault-box-route")

    /** The header of a stored file as read: the newest name that opens, the block it is in, and the stream header. */
    class Read(val name: BoxName?, val block: Int, val stream: ByteArray?)

    /** Reads a whole header [h] ([HEAD] bytes). */
    fun read(h: ByteArray, k: BoxKeys, routeKey: ByteArray, vaultSalt: ByteArray, boxId: ByteArray): Read {
        var best: BoxName? = null
        var at = -1
        for (block in 0..1) {
            val n = openSlot(h, block, k) ?: continue
            if (best == null || n.seq > best.seq) { best = n; at = block }
        }
        // The stream header from a block whose name opened; else from any block that is ours.
        val from = if (at >= 0) at else (0 until BLOCKS).firstOrNull { route(h, it * BLOCK, routeKey, vaultSalt)?.contentEquals(boxId) == true } ?: -1
        return Read(best, at, if (from < 0) null else h.copyOfRange(from * BLOCK + STREAM_AT, (from + 1) * BLOCK))
    }

    private fun openSlot(h: ByteArray, block: Int, k: BoxKeys): BoxName? {
        val at = block * BLOCK
        for (i in 0 until 8) if (h[at + i] != MAGIC[i]) return null
        val s = at + COMMON
        if ((s until s + Gcm.NONCE).all { h[it].toInt() == 0 }) return null // not written yet
        val body = runCatching {
            Gcm.open(k.names, h.copyOfRange(s, s + Gcm.NONCE), h.copyOfRange(s + Gcm.NONCE, s + SLOT), slotAad(h, block))
        }.getOrNull() ?: return null
        val r = ByteBuffer.wrap(body)
        val seq = r.long; val dir = r.get().toInt() == 1; val modified = r.long; val length = r.long
        val n = r.short.toInt() and 0xffff
        if (n > r.remaining()) return null
        return BoxName(seq, dir, modified, length, String(body, r.position(), n, Charsets.UTF_8))
    }

    /**
     * Gives the stored file [f] a new name: written into the block that does not hold the present one, synced and read
     * back, so that a write cut off at any point leaves the present name whole. [h] is the header as read.
     */
    fun rename(f: RandomFile, h: ByteArray, now: Read, k: BoxKeys, routeKey: ByteArray, vaultSalt: ByteArray, boxId: ByteArray, name: BoxName) {
        val good = (0 until BLOCKS).firstOrNull { route(h, it * BLOCK, routeKey, vaultSalt)?.contentEquals(boxId) == true } ?: throw IOException("A stored file is damaged")
        val block = if (now.block == 0) 1 else 0
        // The whole block is written, so that a block that was damaged before is mended too.
        val b = ByteArray(HEAD)
        h.copyInto(b, block * BLOCK, good * BLOCK, good * BLOCK + COMMON)
        h.copyInto(b, block * BLOCK + STREAM_AT, good * BLOCK + STREAM_AT, (good + 1) * BLOCK)
        slot(b, block, k, name).copyInto(b, block * BLOCK + COMMON)
        f.write(block.toLong() * BLOCK, b, block * BLOCK, BLOCK)
        f.sync()
        val back = ByteArray(HEAD)
        if (!Vault.readFully(f, 0, back)) throw IOException("A stored file is short")
        val n = read(back, k, routeKey, vaultSalt, boxId).name
        if (n == null || n.seq != name.seq || n.rel != name.rel) throw IOException("The new name did not read back")
    }

    // ------------------------------------------------------------ content

    internal fun segmentOf(pos: Long): Long = if (pos < FIRST) 0 else 1 + (pos - FIRST) / NEXT
    internal fun segmentStart(seg: Long): Long = if (seg == 0L) 0 else FIRST + (seg - 1) * NEXT
    internal fun segmentAt(seg: Long): Long = if (seg == 0L) HEAD.toLong() else seg * SEG
    internal fun segmentRoom(seg: Long): Int = if (seg == 0L) FIRST else NEXT

    internal fun nonce(stream: ByteArray, seg: Long, last: Boolean, into: ByteArray) {
        System.arraycopy(stream, 33, into, 0, 7)
        into[7] = (seg ushr 24).toByte(); into[8] = (seg ushr 16).toByte(); into[9] = (seg ushr 8).toByte(); into[10] = seg.toByte()
        into[11] = if (last) 1 else 0
    }

    /** Seals content on its way to [out]. [finish] writes the last segment; without it the file is not whole, and says so when read. */
    class Writer(private val out: OutputStream, fileKey: ByteArray, private val stream: ByteArray) {
        private val key = SecretKeySpec(fileKey, "AES")
        private val cipher = Cipher.getInstance(GCM)
        private val plain = ByteArray(SEG)
        private val sealed = ByteArray(SEG)
        private val nonce = ByteArray(Gcm.NONCE)
        private var have = 0
        private var seg = 0L

        fun write(b: ByteArray, off: Int, len: Int) {
            var o = off
            var left = len
            while (left > 0) {
                val room = segmentRoom(seg)
                if (have == room) { flush(false); continue } // more is coming, so this one is not the last
                val n = minOf(left, room - have)
                System.arraycopy(b, o, plain, have, n)
                have += n; o += n; left -= n
            }
        }

        private fun flush(last: Boolean) {
            if (seg > 0xffffffffL) throw IOException("The file is too big")
            nonce(stream, seg, last, nonce)
            cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(TAG * 8, nonce))
            val n = cipher.doFinal(plain, 0, have, sealed, 0)
            out.write(sealed, 0, n)
            seg++
            have = 0
        }

        fun finish() { flush(true); Arrays.fill(plain, 0) }
    }
}

/** Reads a box's file at any position: whole segments are read, checked and opened; nothing of a changed one ever comes out. */
class BoxReader(
    private val file: RandomFile, fileKey: ByteArray, private val stream: ByteArray, size: Long, private val mayRead: () -> Boolean,
) : ContentReader(size) {
    private val key = SecretKeySpec(fileKey, "AES")
    private val cipher = Cipher.getInstance(GCM)
    private val sealed = ByteArray(BoxFile.SEG)
    private var plain: ByteArray? = null
    private var held = -1L
    private var heldLen = 0
    private val nonce = ByteArray(Gcm.NONCE)
    private val last = BoxFile.segmentOf(maxOf(0, size - 1))

    override val usable: Boolean get() = mayRead()

    @Synchronized override fun read(pos: Long, buf: ByteArray, off: Int, len: Int): Int {
        if (!mayRead()) throw BoxLockedException()
        if (pos >= size) return -1
        val want = minOf(len.toLong(), size - pos).toInt()
        var done = 0
        while (done < want) {
            val p = pos + done
            val seg = BoxFile.segmentOf(p)
            val start = BoxFile.segmentStart(seg)
            val segLen = minOf(BoxFile.segmentRoom(seg).toLong(), size - start).toInt()
            // A whole segment asked for goes straight to the caller (Android's cipher wants room for the seal too).
            if (seg != held && p == start && want - done >= segLen && buf.size - (off + done) >= segLen + BoxFile.TAG) {
                open(seg, segLen, buf, off + done)
                done += segLen
                continue
            }
            if (seg != held) {
                val into = plain ?: ByteArray(BoxFile.SEG).also { plain = it }
                held = -1
                open(seg, segLen, into, 0)
                held = seg; heldLen = segLen
            }
            val from = (p - start).toInt()
            val n = minOf(want - done, heldLen - from)
            System.arraycopy(plain!!, from, buf, off + done, n)
            done += n
        }
        return done
    }

    /** For an empty file: its one empty segment is checked too. */
    @Synchronized fun checkEmpty() { if (size == 0L) open(0, 0, ByteArray(BoxFile.SEG), 0) }

    private fun open(seg: Long, segLen: Int, into: ByteArray, at: Int) {
        val want = segLen + BoxFile.TAG
        val from = BoxFile.segmentAt(seg)
        var got = 0
        while (got < want) {
            val n = file.read(from + got, sealed, got, want - got)
            if (n <= 0) throw IOException("A stored file is shorter than it should be")
            got += n
        }
        BoxFile.nonce(stream, seg, seg == last, nonce)
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(BoxFile.TAG * 8, nonce))
        val n = try { cipher.doFinal(sealed, 0, want, into, at) } catch (e: AEADBadTagException) { throw DamagedException() }
        if (n != segLen) throw IOException("A stored file is damaged")
    }

    override fun close() {
        synchronized(this) { plain?.let { Arrays.fill(it, 0) }; held = -1 }
        file.close()
    }
}

/** The encrypted folder is locked: its password has not been typed, or it was locked meanwhile. */
class BoxLockedException : IOException("The encrypted folder is locked")
/** A part of an encrypted file is not as Vault wrote it. */
class DamagedException : IOException("A part of this file was damaged or changed")
