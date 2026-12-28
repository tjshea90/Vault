package com.tjshea.vault.core

import java.util.Arrays
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * scrypt (RFC 7914): turns a password into a key slowly and with a lot of memory on purpose, so that someone who
 * tries passwords on a graphics card gets few tries. Android 10 has none for apps, and no library ships in the APK, so the RFC's algorithm is written out here: Salsa20/8, BlockMix and ROMix below, and its
 * two PBKDF2 steps (one round each) with the platform's HMAC. The tests compare it with the RFC's own examples, with
 * Bouncy Castle and with OpenSSL.
 */
object Scrypt {
    /**
     * [n]: a power of two; needs 128 * [r] * [n] bytes of memory. [stop] is asked now and then: true ends it with a
     * [CancelledException]. Throws OutOfMemoryError when the memory is not there (never a wrong key).
     */
    fun derive(password: ByteArray, salt: ByteArray, n: Int, r: Int, p: Int, size: Int, stop: () -> Boolean = { false }): ByteArray {
        require(n > 1 && n and (n - 1) == 0 && r > 0 && p > 0 && n.toLong() * r * 32 <= Int.MAX_VALUE - 8)
        val block = 128 * r
        val b = oneRound(password, salt, p * block)
        val words = 32 * r
        val v = IntArray(n * words)
        val x = IntArray(words)
        val y = IntArray(words)
        try {
            for (lane in 0 until p) {
                val at = lane * block
                for (i in 0 until words) x[i] = le(b, at + i * 4)
                mix(x, y, v, n, r, stop)
                for (i in 0 until words) putLe(b, at + i * 4, x[i])
            }
            return oneRound(password, b, size)
        } finally {
            Arrays.fill(v, 0); Arrays.fill(x, 0); Arrays.fill(y, 0); Arrays.fill(b, 0)
        }
    }

    /** PBKDF2-HMAC-SHA256 with one round: HMAC(password, salt and the block's number), as many blocks as needed. */
    private fun oneRound(password: ByteArray, salt: ByteArray, size: Int): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        // An empty password is allowed by the RFC, but not as a key here; HMAC pads a key with zeros, so one zero is the same key.
        mac.init(SecretKeySpec(if (password.isEmpty()) ByteArray(1) else password, "HmacSHA256"))
        val out = ByteArray(size)
        var done = 0
        var i = 1
        while (done < size) {
            mac.update(salt)
            mac.update(byteArrayOf((i ushr 24).toByte(), (i ushr 16).toByte(), (i ushr 8).toByte(), i.toByte()))
            val t = mac.doFinal()
            val k = minOf(t.size, size - done)
            t.copyInto(out, done, 0, k)
            Arrays.fill(t, 0)
            done += k
            i++
        }
        return out
    }

    private fun le(b: ByteArray, i: Int): Int =
        (b[i].toInt() and 0xff) or ((b[i + 1].toInt() and 0xff) shl 8) or ((b[i + 2].toInt() and 0xff) shl 16) or (b[i + 3].toInt() shl 24)

    private fun putLe(b: ByteArray, i: Int, v: Int) {
        b[i] = v.toByte(); b[i + 1] = (v ushr 8).toByte(); b[i + 2] = (v ushr 16).toByte(); b[i + 3] = (v ushr 24).toByte()
    }

    /** ROMix: fills [v] with [n] successive blocks, then reads it back in an order only the values themselves tell. */
    private fun mix(x: IntArray, y: IntArray, v: IntArray, n: Int, r: Int, stop: () -> Boolean) {
        val words = 32 * r
        var i = 0
        while (i < n) {
            if (i and 1023 == 0 && stop()) throw CancelledException()
            System.arraycopy(x, 0, v, i * words, words)
            System.arraycopy(x, 0, y, 0, words)
            blockMix(y, x, r)
            i++
        }
        i = 0
        while (i < n) {
            if (i and 1023 == 0 && stop()) throw CancelledException()
            val from = (x[words - 16] and (n - 1)) * words
            for (k in 0 until words) y[k] = x[k] xor v[from + k]
            blockMix(y, x, r)
            i++
        }
    }

    /** BlockMix with Salsa20/8: [from] into [to] (two different arrays). */
    private fun blockMix(from: IntArray, to: IntArray, r: Int) {
        val last = 32 * r - 16
        var a0 = from[last]; var a1 = from[last + 1]; var a2 = from[last + 2]; var a3 = from[last + 3]
        var a4 = from[last + 4]; var a5 = from[last + 5]; var a6 = from[last + 6]; var a7 = from[last + 7]
        var a8 = from[last + 8]; var a9 = from[last + 9]; var a10 = from[last + 10]; var a11 = from[last + 11]
        var a12 = from[last + 12]; var a13 = from[last + 13]; var a14 = from[last + 14]; var a15 = from[last + 15]
        for (i in 0 until 2 * r) {
            val f = i * 16
            a0 = a0 xor from[f]; a1 = a1 xor from[f + 1]; a2 = a2 xor from[f + 2]; a3 = a3 xor from[f + 3]
            a4 = a4 xor from[f + 4]; a5 = a5 xor from[f + 5]; a6 = a6 xor from[f + 6]; a7 = a7 xor from[f + 7]
            a8 = a8 xor from[f + 8]; a9 = a9 xor from[f + 9]; a10 = a10 xor from[f + 10]; a11 = a11 xor from[f + 11]
            a12 = a12 xor from[f + 12]; a13 = a13 xor from[f + 13]; a14 = a14 xor from[f + 14]; a15 = a15 xor from[f + 15]
            var x0 = a0; var x1 = a1; var x2 = a2; var x3 = a3; var x4 = a4; var x5 = a5; var x6 = a6; var x7 = a7
            var x8 = a8; var x9 = a9; var x10 = a10; var x11 = a11; var x12 = a12; var x13 = a13; var x14 = a14; var x15 = a15
            for (round in 0 until 4) {
                x4 = x4 xor Integer.rotateLeft(x0 + x12, 7); x8 = x8 xor Integer.rotateLeft(x4 + x0, 9)
                x12 = x12 xor Integer.rotateLeft(x8 + x4, 13); x0 = x0 xor Integer.rotateLeft(x12 + x8, 18)
                x9 = x9 xor Integer.rotateLeft(x5 + x1, 7); x13 = x13 xor Integer.rotateLeft(x9 + x5, 9)
                x1 = x1 xor Integer.rotateLeft(x13 + x9, 13); x5 = x5 xor Integer.rotateLeft(x1 + x13, 18)
                x14 = x14 xor Integer.rotateLeft(x10 + x6, 7); x2 = x2 xor Integer.rotateLeft(x14 + x10, 9)
                x6 = x6 xor Integer.rotateLeft(x2 + x14, 13); x10 = x10 xor Integer.rotateLeft(x6 + x2, 18)
                x3 = x3 xor Integer.rotateLeft(x15 + x11, 7); x7 = x7 xor Integer.rotateLeft(x3 + x15, 9)
                x11 = x11 xor Integer.rotateLeft(x7 + x3, 13); x15 = x15 xor Integer.rotateLeft(x11 + x7, 18)
                x1 = x1 xor Integer.rotateLeft(x0 + x3, 7); x2 = x2 xor Integer.rotateLeft(x1 + x0, 9)
                x3 = x3 xor Integer.rotateLeft(x2 + x1, 13); x0 = x0 xor Integer.rotateLeft(x3 + x2, 18)
                x6 = x6 xor Integer.rotateLeft(x5 + x4, 7); x7 = x7 xor Integer.rotateLeft(x6 + x5, 9)
                x4 = x4 xor Integer.rotateLeft(x7 + x6, 13); x5 = x5 xor Integer.rotateLeft(x4 + x7, 18)
                x11 = x11 xor Integer.rotateLeft(x10 + x9, 7); x8 = x8 xor Integer.rotateLeft(x11 + x10, 9)
                x9 = x9 xor Integer.rotateLeft(x8 + x11, 13); x10 = x10 xor Integer.rotateLeft(x9 + x8, 18)
                x12 = x12 xor Integer.rotateLeft(x15 + x14, 7); x13 = x13 xor Integer.rotateLeft(x12 + x15, 9)
                x14 = x14 xor Integer.rotateLeft(x13 + x12, 13); x15 = x15 xor Integer.rotateLeft(x14 + x13, 18)
            }
            a0 += x0; a1 += x1; a2 += x2; a3 += x3; a4 += x4; a5 += x5; a6 += x6; a7 += x7
            a8 += x8; a9 += x9; a10 += x10; a11 += x11; a12 += x12; a13 += x13; a14 += x14; a15 += x15
            // Even blocks to the first half, odd ones to the second.
            val t = ((i ushr 1) + (i and 1) * r) * 16
            to[t] = a0; to[t + 1] = a1; to[t + 2] = a2; to[t + 3] = a3; to[t + 4] = a4; to[t + 5] = a5; to[t + 6] = a6; to[t + 7] = a7
            to[t + 8] = a8; to[t + 9] = a9; to[t + 10] = a10; to[t + 11] = a11; to[t + 12] = a12; to[t + 13] = a13; to[t + 14] = a14; to[t + 15] = a15
        }
    }
}

/** HKDF-SHA256 (RFC 5869) for a key of 32 bytes: one step of its second half is enough for that. */
fun hkdf(key: ByteArray, salt: ByteArray, info: ByteArray): ByteArray {
    val mac = Mac.getInstance("HmacSHA256")
    mac.init(SecretKeySpec(if (salt.isEmpty()) ByteArray(32) else salt, "HmacSHA256"))
    val prk = mac.doFinal(key)
    mac.init(SecretKeySpec(prk, "HmacSHA256"))
    Arrays.fill(prk, 0)
    mac.update(info)
    return mac.doFinal(byteArrayOf(1))
}
