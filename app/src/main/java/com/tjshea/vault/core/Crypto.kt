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
 * Light protection, on purpose (Tj, 2026-12-16): the goal is hiding files from file managers, galleries
 * and guests, not resisting a lab. Names and folders are encrypted (AES-GCM) inside each file's header;
 * only the first [Scrambler.SCRAMBLE_LEN] bytes of the content are scrambled (AES-CTR), so opening,
 * seeking and playing large movies costs next to nothing on the MT8168.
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

/** XORs the first [SCRAMBLE_LEN] bytes of a file's content with an AES-CTR keystream. Symmetric. */
class Scrambler(key: ByteArray, iv: ByteArray, contentLength: Long) {
    companion object {
        const val SCRAMBLE_LEN = 64 * 1024
    }

    private val stream: ByteArray = run {
        val n = minOf(SCRAMBLE_LEN.toLong(), maxOf(contentLength, 0L)).toInt()
        if (n == 0) ByteArray(0) else {
            val c = Cipher.getInstance("AES/CTR/NoPadding")
            c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
            c.doFinal(ByteArray(n))
        }
    }

    /** Applies the keystream to [len] bytes of [buf] at [off] that sit at content position [pos]. */
    fun apply(pos: Long, buf: ByteArray, off: Int, len: Int) {
        if (pos >= stream.size || len <= 0) return
        val end = minOf(stream.size.toLong(), pos + len).toInt()
        var i = pos.toInt()
        var j = off
        while (i < end) {
            buf[j] = (buf[j].toInt() xor stream[i].toInt()).toByte()
            i++; j++
        }
    }
}

internal fun ByteArray.readIntAt(pos: Int): Int = ByteBuffer.wrap(this, pos, 4).int
internal fun ByteArray.writeIntAt(pos: Int, v: Int) { ByteBuffer.wrap(this, pos, 4).putInt(v) }
