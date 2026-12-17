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
 * Names and folders are encrypted (AES-GCM) inside each file's header, and the whole content is
 * scrambled with AES-CTR (format v2, from 1.0.4), so nothing in a stored file can be read without the
 * recovery code or the PIN. CTR can start at any byte, so seeking in a movie costs one AES block.
 * Files stored by 1.0.3 and older (format v1) had only their first [Scrambler.SCRAMBLE_LEN] bytes
 * scrambled; they still open, and the app re-stores them in v2 in the background (Vault.upgradeOne).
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

/**
 * The content scrambler, symmetric (the same call scrambles and unscrambles).
 * [full] (v2): every byte is XORed with the AES-CTR keystream that starts at [iv] (the counter is the
 * whole 16-byte IV as one big-endian number, as Java, BoringSSL and Python's cryptography all do).
 * Not full (v1): only the first [SCRAMBLE_LEN] bytes; the keystream is the same, so a v1 file's first
 * 64 KB look exactly like a v2 file's.
 */
class Scrambler(private val key: ByteArray, private val iv: ByteArray, contentLength: Long, val full: Boolean = false) {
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
    fun apply(pos: Long, buf: ByteArray, off: Int, len: Int) {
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
