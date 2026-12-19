package com.tjshea.vault.core

import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * Names and folders are sealed (AES-GCM) in each stored file, so they cannot be read without the recovery
 * code or the PIN. The content is scrambled lightly (format v3, from 1.1.0: [LightScrambler]), because the
 * goal is hiding files from file managers, galleries and guests on a weak tablet, not strong encryption.
 * Older files still open: v2 (1.0.4, whole content AES-CTR) and v1 (1.0.3, first 64 KB); the app re-stores
 * them in v3 in the background (Vault.upgradeOne), so they open as fast as new ones.
 */
object Rand {
    private val rnd = SecureRandom()
    fun bytes(n: Int): ByteArray = ByteArray(n).also { rnd.nextBytes(it) }
    fun hex(nBytes: Int): String = bytes(nBytes).joinToString("") { "%02x".format(it) }
}

/** The recovery code: 20 Crockford base32 characters (100 bits), shown as XXXX-XXXX-XXXX-XXXX-XXXX. */
object RecoveryCode {
    private const val ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"
    const val LENGTH = 20

    fun generate(): String {
        val b = Rand.bytes(LENGTH)
        return String(CharArray(LENGTH) { ALPHABET[(b[it].toInt() and 0xff) % 32] })
    }

    /** Uppercases and fixes look-alikes (O to 0, I and L to 1); null when it is not 20 valid characters. */
    fun normalize(input: String): String? {
        val sb = StringBuilder()
        for (ch in input.uppercase()) {
            val c = when (ch) {
                'O' -> '0'
                'I', 'L' -> '1'
                else -> ch
            }
            if (c in ALPHABET) sb.append(c) else if (c.isLetterOrDigit()) return null
        }
        return if (sb.length == LENGTH) sb.toString() else null
    }

    fun format(code: String): String = code.chunked(4).joinToString("-")
}

/** Keys of one vault, derived from its recovery code and the salt kept in the vault folder. */
class VaultKeys(val enc: ByteArray, val verifier: ByteArray) {
    companion object {
        const val ITERATIONS = 12_000

        fun derive(code: String, salt: ByteArray, iterations: Int = ITERATIONS): VaultKeys {
            val master = pbkdf2(code.toCharArray(), salt, iterations)
            return VaultKeys(hmac(master, "vault-enc"), hmac(master, "vault-verify"))
        }
    }

    fun matches(verifier: ByteArray): Boolean = MessageDigest.isEqual(this.verifier, verifier)
}

fun pbkdf2(secret: CharArray, salt: ByteArray, iterations: Int): ByteArray {
    val spec = PBEKeySpec(secret, salt, iterations, 256)
    return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
}

fun hmac(key: ByteArray, label: String): ByteArray {
    val mac = Mac.getInstance("HmacSHA256")
    mac.init(SecretKeySpec(key, "HmacSHA256"))
    return mac.doFinal(label.toByteArray())
}

object Gcm {
    const val NONCE = 12
    const val TAG = 16

    fun seal(key: ByteArray, nonce: ByteArray, plain: ByteArray, aad: ByteArray? = null): ByteArray {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG * 8, nonce))
        if (aad != null) c.updateAAD(aad)
        return c.doFinal(plain)
    }

    /** Throws (AEADBadTagException) when the key is wrong or the bytes were changed. */
    fun open(key: ByteArray, nonce: ByteArray, sealed: ByteArray, aad: ByteArray? = null): ByteArray {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG * 8, nonce))
        if (aad != null) c.updateAAD(aad)
        return c.doFinal(sealed)
    }

    /** nonce + ciphertext in one array. */
    fun sealPacked(key: ByteArray, plain: ByteArray): ByteArray {
        val n = Rand.bytes(NONCE)
        return n + seal(key, n, plain)
    }

    fun openPacked(key: ByteArray, packed: ByteArray): ByteArray =
        open(key, packed.copyOfRange(0, NONCE), packed.copyOfRange(NONCE, packed.size))
}

/** Scrambles or unscrambles (the same call does both) content bytes at a content position. */
interface ContentScrambler {
    /** Applies the scrambling to [len] bytes of [buf] at [off] that sit at content position [pos]. */
    fun apply(pos: Long, buf: ByteArray, off: Int, len: Int)
}

/**
 * The light scrambling of format v3 (from 1.1.0): only the first [BlobFooter.HEAD] and the last
 * [BlobFooter.TAIL] bytes of a file are XORed with the file's own 64 KiB pad (the AES-CTR keystream of the
 * file's IV, made once when the file is opened). The middle is stored as it is. That is enough to hide what a
 * file is (no picture, film, document or archive opens or shows a preview without its start and end) while
 * costing almost nothing: a file is moved into the vault by renaming it and rewriting at most 1.25 MiB, and
 * reading it back is a table lookup on those parts and nothing at all on the rest. It is hiding, not strong
 * encryption, as Tj asked (2026-12-19). Names and folders are still sealed with AES-GCM in the footer.
 */
class LightScrambler(private val pad: ByteArray, private val length: Long) : ContentScrambler {
    companion object {
        const val PAD = 64 * 1024
        private const val MASK = PAD - 1

        /** The pad of the file with [iv]: the first [PAD] bytes of its AES-CTR keystream. */
        fun pad(key: ByteArray, iv: ByteArray): ByteArray {
            val c = Cipher.getInstance("AES/CTR/NoPadding")
            c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
            return c.doFinal(ByteArray(PAD))
        }

        fun of(key: ByteArray, iv: ByteArray, length: Long) = LightScrambler(pad(key, iv), length)
    }

    private val headEnd = BlobFooter.head(length)
    private val tailStart = length - BlobFooter.tail(length)

    override fun apply(pos: Long, buf: ByteArray, off: Int, len: Int) {
        if (len <= 0) return
        val end = pos + len
        // Head: [0, headEnd)
        if (pos < headEnd) xor(pos, minOf(end, headEnd), buf, off - pos)
        // Tail: [tailStart, length)
        if (end > tailStart && pos < length) {
            val a = maxOf(pos, tailStart)
            xor(a, minOf(end, length), buf, off - pos)
        }
    }

    /** XORs content positions [from, to) of [buf], where position p sits at buf[base + p]. */
    private fun xor(from: Long, to: Long, buf: ByteArray, base: Long) {
        val pad = pad
        var i = (base + from).toInt()
        val stop = i + (to - from).toInt()
        var k = (from and MASK.toLong()).toInt()
        while (i < stop) {
            buf[i] = (buf[i].toInt() xor pad[k].toInt()).toByte()
            i++
            k = (k + 1) and MASK
        }
    }
}

/**
 * The content scrambler of formats v1 and v2, symmetric (the same call scrambles and unscrambles).
 * [full] (v2): every byte is XORed with the AES-CTR keystream that starts at [iv] (the counter is the
 * whole 16-byte IV as one big-endian number, as Java, BoringSSL and Python's cryptography all do).
 * Not full (v1): only the first [SCRAMBLE_LEN] bytes; the keystream is the same, so a v1 file's first
 * 64 KB look exactly like a v2 file's.
 */
class Scrambler(private val key: ByteArray, private val iv: ByteArray, contentLength: Long, val full: Boolean = false) : ContentScrambler {
    companion object {
        const val SCRAMBLE_LEN = 64 * 1024

        /** [iv] plus [blocks], as 128-bit big-endian numbers (wrapping), for a counter that starts there. */
        fun counterAt(iv: ByteArray, blocks: Long): ByteArray {
            val out = iv.copyOf()
            var carry = blocks
            var i = 15
            while (i >= 0 && carry != 0L) {
                val sum = (out[i].toLong() and 0xff) + (carry and 0xff)
                out[i] = sum.toByte()
                carry = (carry ushr 8) + (sum ushr 8)
                i--
            }
            return out
        }
    }

    private val stream: ByteArray = if (full) ByteArray(0) else run {
        val n = minOf(SCRAMBLE_LEN.toLong(), maxOf(contentLength, 0L)).toInt()
        if (n == 0) ByteArray(0) else {
            val c = Cipher.getInstance("AES/CTR/NoPadding")
            c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
            c.doFinal(ByteArray(n))
        }
    }

    private var cipher: Cipher? = null
    /** The content position the cipher continues at, or -1 when it must be set up again. */
    private var next = -1L
    private val skip = ByteArray(16)

    /** Applies the keystream to [len] bytes of [buf] at [off] that sit at content position [pos]. */
    override fun apply(pos: Long, buf: ByteArray, off: Int, len: Int) {
        if (len <= 0) return
        if (full) { applyFull(pos, buf, off, len); return }
        if (pos >= stream.size) return
        val end = minOf(stream.size.toLong(), pos + len).toInt()
        var i = pos.toInt()
        var j = off
        while (i < end) {
            buf[j] = (buf[j].toInt() xor stream[i].toInt()).toByte()
            i++; j++
        }
    }

    @Synchronized private fun applyFull(pos: Long, buf: ByteArray, off: Int, len: Int) {
        var c = cipher
        if (c == null || pos != next) {
            c = c ?: Cipher.getInstance("AES/CTR/NoPadding")
            c!!.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(counterAt(iv, pos ushr 4)))
            val into = (pos and 15).toInt()
            if (into > 0) c.update(skip, 0, into, skip, 0)
            cipher = c
        }
        val n = c.update(buf, off, len, buf, off)
        if (n != len) throw IllegalStateException("AES-CTR returned $n of $len bytes")
        next = pos + len
    }
}

internal fun ByteArray.readIntAt(pos: Int): Int = ByteBuffer.wrap(this, pos, 4).int
internal fun ByteArray.writeIntAt(pos: Int, v: Int) { ByteBuffer.wrap(this, pos, 4).putInt(v) }
