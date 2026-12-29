package com.tjshea.vault.core

import com.google.crypto.tink.subtle.AesGcmHkdfStreaming
import org.bouncycastle.crypto.digests.SHA256Digest
import org.bouncycastle.crypto.generators.HKDFBytesGenerator
import org.bouncycastle.crypto.generators.SCrypt
import org.bouncycastle.crypto.params.HKDFParameters
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import kotlin.random.Random

/** The encryption of encrypted folders (1.3.0) against the RFCs and two well-known libraries, and against changed files. */
class BoxFormatTest {
    @Before fun realSetting() { Kdf.quickForTests = false }

    private fun hex(b: ByteArray) = bytesToHex(b)
    private fun utf(s: String) = s.toByteArray()

    // ------------------------------------------------------------ the password step

    /** RFC 7914, section 12 (the last of its four, with 1 GB of memory, is left out). */
    @Test fun scrypt_givesTheRfcsOwnResults() {
        assertEquals(
            "77d6576238657b203b19ca42c18a0497f16b4844e3074ae8dfdffa3fede21442fcd0069ded0948f8326a753a0fc81f17e8d3e0fb2e0d3628cf35e20c38d18906",
            hex(Scrypt.derive(utf(""), utf(""), 16, 1, 1, 64)),
        )
        assertEquals(
            "fdbabe1c9d3472007856e7190d01e9fe7c6ad7cbc8237830e77376634b3731622eaf30d92e22a3886ff109279d9830dac727afb94a83ee6d8360cbdfa2cc0640",
            hex(Scrypt.derive(utf("password"), utf("NaCl"), 1024, 8, 16, 64)),
        )
        assertEquals(
            "7023bdcb3afd7348461c06cd81fd38ebfda8fbba904f8e3ea9b543f6545da1f2d5432955613f0fcf62d49705242a9af9e61e85dc0d651e40dfcf017b45575887",
            hex(Scrypt.derive(utf("pleaseletmein"), utf("SodiumChloride"), 16384, 8, 1, 64)),
        )
    }

    @Test fun scrypt_agreesWithBouncyCastle() {
        val rnd = Random(1)
        repeat(60) {
            val pw = rnd.nextBytes(rnd.nextInt(1, 150)); val salt = rnd.nextBytes(rnd.nextInt(0, 70))
            val n = 1 shl rnd.nextInt(1, 11); val r = rnd.nextInt(1, 10); val p = rnd.nextInt(1, 5); val size = rnd.nextInt(1, 130)
            if (r == 1 && n >= 65536) return@repeat
            assertArrayEquals("n=$n r=$r p=$p", SCrypt.generate(pw, salt, n, r, p, size), Scrypt.derive(pw, salt, n, r, p, size))
        }
    }

    /** The setting that really is used, once. */
    @Test fun scrypt_atVaultsOwnSetting_agreesWithBouncyCastle() {
        val k = Kdf.fresh()
        assertEquals(15, k.log2N); assertEquals(8, k.r); assertEquals(3, k.p); assertEquals(32, k.salt.size)
        val pw = passwordBytes("Größe und ein Pferd".toCharArray())
        assertArrayEquals(SCrypt.generate(pw, k.salt, 32768, 8, 3, 32), k.derive(pw) { false })
    }

    @Test fun scrypt_stopsWhenAsked() {
        var asked = 0
        try { Scrypt.derive(utf("x"), utf("y"), 32768, 8, 3, 32) { ++asked > 5 }; fail() } catch (_: CancelledException) {}
        assertEquals(6, asked)
    }

    @Test fun hkdf_agreesWithBouncyCastle() {
        val rnd = Random(2)
        repeat(50) {
            val key = rnd.nextBytes(32); val salt = rnd.nextBytes(rnd.nextInt(0, 40)); val info = rnd.nextBytes(rnd.nextInt(0, 60))
            val g = HKDFBytesGenerator(SHA256Digest()).apply { init(HKDFParameters(key, salt, info)) }
            val out = ByteArray(32).also { g.generateBytes(it, 0, 32) }
            assertArrayEquals(out, hkdf(key, salt, info))
        }
    }

    @Test fun password_isTheSameHoweverTheKeyboardWritesIt() {
        // An é as one character, and as e with an accent after it.
        assertArrayEquals(passwordBytes("caf\u00e9 au lait".toCharArray()), passwordBytes("cafe\u0301 au lait".toCharArray()))
        assertArrayEquals("caf\u00e9".toByteArray(Charsets.UTF_8), passwordBytes("cafe\u0301".toCharArray()))
        assertFalse(passwordBytes("Secret 12".toCharArray()).contentEquals(passwordBytes("secret 12".toCharArray())))
    }

    @Test fun password_rules() {
        for (bad in listOf("", "short", "1234567", "12345678", "123456789012", " leading1", "trailing1 ")) assertNotNull(bad, Boxes.passwordProblem(bad.toCharArray()))
        for (good in listOf("longer than 8", "12345678a", "pässwörter")) assertNull(good, Boxes.passwordProblem(good.toCharArray()))
    }

    // ------------------------------------------------------------ the record

    private val vk = Rand.bytes(32)
    private val salt = Rand.bytes(16)

    @Test fun record_opensOnlyWithItsPassword() {
        val pw = utf("correct horse battery")
        val (r, key) = BoxRecord.create("Docs/Money", pw)
        val b = r.bytes(vk, salt)
        assertEquals(BoxRecord.SIZE, b.size)
        val back = BoxRecord.parse(b, vk, salt)
        assertTrue(back.sameAs(r)); assertEquals("Docs/Money", back.path)
        assertArrayEquals(key, back.unlock(pw))
        assertNull(back.unlock(utf("correct horse batterz")))
        assertNull(back.unlock(utf("")))
        // Another copy of the same record looks quite different.
        val b2 = r.bytes(vk, salt)
        assertTrue((28 until b.size).count { b[it] == b2[it] } < 60)
        assertFalse(String(b, Charsets.ISO_8859_1).contains("Money"))
    }

    @Test fun record_anyChangedByteIsNoticed() {
        val (r, _) = BoxRecord.create("Money", utf("a password"))
        val b = r.bytes(vk, salt)
        val rnd = Random(3)
        for (i in (0 until 200) + List(400) { rnd.nextInt(b.size) }) {
            val c = b.copyOf(); c[i] = (c[i].toInt() xor (1 shl rnd.nextInt(8))).toByte()
            assertTrue("byte $i", runCatching { BoxRecord.parse(c, vk, salt) }.isFailure)
        }
        assertTrue(runCatching { BoxRecord.parse(b, Rand.bytes(32), salt) }.isFailure)
        assertTrue(runCatching { BoxRecord.parse(b, vk, Rand.bytes(16)) }.isFailure)
    }

    // ------------------------------------------------------------ contents

    private class Mem(var b: ByteArray) : RandomFile {
        override val length get() = b.size.toLong()
        override fun read(pos: Long, buf: ByteArray, off: Int, len: Int): Int {
            if (pos >= b.size) return -1
            val n = minOf(len, b.size - pos.toInt(), 50_000) // a store may give less than asked for
            System.arraycopy(b, pos.toInt(), buf, off, n); return n
        }
        override fun write(pos: Long, buf: ByteArray, off: Int, len: Int) { System.arraycopy(buf, off, b, pos.toInt(), len) }
        override fun sync() {}
        override fun truncate(size: Long) { b = b.copyOf(size.toInt()) }
        override fun close() {}
    }

    private val keys = BoxKeys.of(Rand.bytes(32))
    private val id = Rand.bytes(16)
    private val first = BoxFile.SEG - BoxFile.HEAD - BoxFile.TAG
    private val next = BoxFile.SEG - BoxFile.TAG

    /** Sizes around every border the format has. */
    private val sizes = listOf(0, 1, 15, 16, 17, 4095, first - 1, first, first + 1, first + 16, first + 17, first + next - 1, first + next, first + next + 1, first + 2 * next, first + 2 * next + 1, 300_000)

    private fun store(content: ByteArray, name: String = "Tax/letter.pdf", chunk: Int = 7777): Mem {
        val stream = BoxFile.newStream()
        val out = ByteArrayOutputStream()
        out.write(ByteArray(BoxFile.HEAD))
        val w = BoxFile.Writer(out, BoxFile.contentKey(keys, id, stream), stream)
        var o = 0
        while (o < content.size) { val n = minOf(chunk, content.size - o); w.write(content, o, n); o += n }
        w.finish()
        val b = out.toByteArray()
        BoxFile.header(vk, salt, id, keys, stream, BoxName(1, false, 77, content.size.toLong(), name)).copyInto(b)
        return Mem(b)
    }
    private fun open(f: Mem, size: Int, stream: ByteArray = f.b.copyOfRange(4056, 4096)) =
        BoxReader(f, BoxFile.contentKey(keys, id, stream), stream, size.toLong()) { true }
    private fun readAll(f: Mem, size: Int, buf: Int = 128 * 1024): ByteArray {
        val r = open(f, size)
        r.checkEmpty()
        val out = ByteArrayOutputStream()
        val b = ByteArray(buf)
        var pos = 0L
        while (true) { val n = r.read(pos, b, 0, b.size); if (n < 0) break; assertTrue(n > 0); out.write(b, 0, n); pos += n }
        return out.toByteArray()
    }

    private fun tink() = AesGcmHkdfStreaming(keys.content, "HmacSha256", 32, BoxFile.SEG, BoxFile.HEAD - BoxFile.STREAM)
    private val aad = "vault-box-4".toByteArray() + id

    @Test fun sizes_addUp() {
        for (n in sizes) {
            val f = store(Random(n).nextBytes(n))
            assertEquals("$n", f.length, BoxFile.storedLength(n.toLong()))
            assertEquals("$n", n.toLong(), BoxFile.contentLength(f.length))
        }
        for (n in 0L..400_000L) { val s = BoxFile.storedLength(n); if (BoxFile.contentLength(s) != n) fail("$n -> $s -> ${BoxFile.contentLength(s)}") }
        val big = 40L * 1024 * 1024 * 1024 + 12345
        assertEquals(big, BoxFile.contentLength(BoxFile.storedLength(big)))
        assertEquals(-1, BoxFile.contentLength(BoxFile.HEAD.toLong()))
        assertEquals(-1, BoxFile.contentLength(BoxFile.SEG + 16L))
    }

    @Test fun whatVaultWrites_googlesTinkReads() {
        for (n in sizes) {
            val c = Random(n).nextBytes(n)
            val f = store(c)
            val s = ByteArrayInputStream(f.b, BoxFile.HEAD - BoxFile.STREAM, f.b.size)
            assertArrayEquals("$n", c, tink().newDecryptingStream(s, aad).readBytes())
        }
    }

    @Test fun whatGooglesTinkWrites_vaultReads() {
        for (n in sizes) {
            val c = Random(n + 1).nextBytes(n)
            val out = ByteArrayOutputStream()
            out.write(ByteArray(BoxFile.HEAD - BoxFile.STREAM))
            val t = tink().newEncryptingStream(out, aad)
            t.write(c); t.close()
            val f = Mem(out.toByteArray())
            val stream = f.b.copyOfRange(BoxFile.HEAD - BoxFile.STREAM, BoxFile.HEAD)
            val r = open(f, n, stream)
            r.checkEmpty()
            assertArrayEquals("$n", c, r.inputStream().readBytes())
        }
    }

    @Test fun seeking_readsTheSameFromAnywhere() {
        val n = first + 3 * next + 1234
        val c = Random(9).nextBytes(n)
        val r = open(store(c), n)
        val rnd = Random(10)
        repeat(4000) {
            val pos = when (rnd.nextInt(4)) { 0 -> rnd.nextInt(n); 1 -> first + next * rnd.nextInt(3); 2 -> maxOf(0, first + next * rnd.nextInt(3) - rnd.nextInt(40)); else -> n - 1 - rnd.nextInt(100) }
            val len = listOf(1, 16, 100, 4096, 65520, 65536, 131072, 200_000)[rnd.nextInt(8)]
            val off = rnd.nextInt(20)
            val b = ByteArray(off + len + 5) { 0x55 }
            val got = r.read(pos.toLong(), b, off, len)
            assertEquals(minOf(len, n - pos), got)
            for (i in 0 until got) if (b[off + i] != c[pos + i]) fail("at $pos+$i, $len bytes")
            for (i in 0 until off) assertEquals(0x55.toByte(), b[i])
        }
        assertEquals(-1, r.read(n.toLong(), ByteArray(5), 0, 5))
    }

    /** Whatever is changed, swapped, cut or added: an error, or the right bytes, never wrong ones. */
    @Test fun changedContent_neverComesOut() {
        val n = first + 2 * next + 500
        val c = Random(11).nextBytes(n)
        val good = store(c).b
        val rnd = Random(12)
        fun broken(what: String, b: ByteArray) {
            val got = runCatching { readAll(Mem(b), n) }
            if (got.isSuccess) fail("$what went unnoticed (${if (got.getOrThrow().contentEquals(c)) "right" else "WRONG"} bytes)")
        }
        repeat(300) {
            val b = good.copyOf()
            val at = BoxFile.HEAD + rnd.nextInt(b.size - BoxFile.HEAD)
            b[at] = (b[at].toInt() xor (1 shl rnd.nextInt(8))).toByte()
            broken("byte $at", b)
        }
        // Two whole segments swapped.
        run {
            val b = good.copyOf()
            good.copyInto(b, BoxFile.SEG, 2 * BoxFile.SEG, 3 * BoxFile.SEG); good.copyInto(b, 2 * BoxFile.SEG, BoxFile.SEG, 2 * BoxFile.SEG)
            broken("swapped segments", b)
        }
        // Cut off at a segment's end: the length says so, and so does the last segment, which is not marked as the last.
        for (cut in listOf(BoxFile.SEG, 2 * BoxFile.SEG, 3 * BoxFile.SEG, good.size - 1)) {
            val b = good.copyOf(cut)
            broken("cut at $cut", b)
            val shorter = BoxFile.contentLength(cut.toLong())
            if (shorter > 0) assertTrue("cut at $cut, read by its length", runCatching { readAll(Mem(b), shorter.toInt()) }.isFailure)
        }
        // The segments of another file of the same folder.
        run {
            val b = good.copyOf(); store(c).b.copyInto(b, BoxFile.SEG, BoxFile.SEG, 2 * BoxFile.SEG)
            broken("another file's segment", b)
        }
        // Another folder with the same password would still not open it: its id is part of the key.
        val s = good.copyOfRange(4056, 4096)
        assertTrue(runCatching { BoxReader(Mem(good), BoxFile.contentKey(keys, Rand.bytes(16), s), s, n.toLong()) { true }.read(0, ByteArray(10), 0, 10) }.isFailure)
        assertTrue(runCatching { val b = good.copyOf(BoxFile.HEAD + 16); b[BoxFile.HEAD] = 1; open(Mem(b), 0).checkEmpty() }.isFailure)
    }

    @Test fun sameFileTwice_looksDifferent() {
        val c = ByteArray(200_000)
        val a = store(c).b; val b = store(c).b
        assertTrue((BoxFile.HEAD until a.size).count { a[it] == b[it] } < a.size / 100)
    }

    // ------------------------------------------------------------ names

    private val route = BoxFile.routeKey(vk)
    private fun names(f: Mem) = BoxFile.read(f.b.copyOf(BoxFile.HEAD), keys, route, salt, id)

    @Test fun name_isSealed_andRenamesTakeTurns() {
        val f = store(ByteArray(10), "Tax/2025 return.pdf")
        assertFalse(String(f.b, Charsets.ISO_8859_1).contains("return"))
        for (i in 0..2) assertArrayEquals(id, BoxFile.route(f.b, i * 4096, route, salt))
        assertNull(BoxFile.route(f.b, 0, BoxFile.routeKey(Rand.bytes(32)), salt))
        var now = names(f)
        assertEquals("Tax/2025 return.pdf", now.name!!.rel); assertEquals(0, now.block)
        for (i in 2..7) {
            val before = f.b.copyOf()
            BoxFile.rename(f, f.b.copyOf(BoxFile.HEAD), now, keys, route, salt, id, BoxName(i.toLong(), false, 77, 10, "Tax/name $i.pdf"))
            now = names(f)
            assertEquals("Tax/name $i.pdf", now.name!!.rel)
            assertEquals((i + 1) % 2, now.block)
            // Only one of the two blocks was written: the content, the third block and the other name are as they were.
            val from = now.block * 4096
            for (at in before.indices) if (at !in from until from + 4096 && before[at] != f.b[at]) fail("byte $at changed")
        }
    }

    @Test fun name_cutOffWhileWritten_theOldOneStays() {
        val f = store(ByteArray(10), "old name")
        val h = f.b.copyOf(BoxFile.HEAD)
        BoxFile.rename(f, h, names(f), keys, route, salt, id, BoxName(2, false, 77, 10, "new name"))
        val done = f.b.copyOf()
        for (cut in 0..4096 step 37) {
            f.b = done.copyOf(); h.copyInto(f.b, 4096 + cut, 4096 + cut, 8192) // only the first [cut] bytes of the block reached the disk
            assertTrue("cut at $cut", names(f).name!!.rel in listOf("old name", "new name"))
            assertNotNull(names(f).stream)
        }
        // A block that is gone altogether: the other one still says everything, and the next rename mends it.
        for (block in 0..2) {
            f.b = done.copyOf(); ByteArray(4096).copyInto(f.b, block * 4096)
            val now = names(f)
            assertEquals(if (block == 1) "old name" else "new name", now.name!!.rel)
            assertArrayEquals(done.copyOfRange(4056, 4096), now.stream)
        }
    }

    @Test fun name_changedBlocks_neverGiveAWrongName() {
        val f = store(ByteArray(10), "the name")
        val rnd = Random(20)
        val good = f.b.copyOf()
        repeat(600) {
            f.b = good.copyOf()
            val at = rnd.nextInt(4096)
            f.b[at] = (f.b[at].toInt() xor (1 shl rnd.nextInt(8))).toByte()
            val r = names(f)
            // Bytes 2048 to 4055 of a block hold nothing.
            if (r.name != null) { assertEquals("the name", r.name!!.rel); assertTrue("byte $at", at in 2048 until 4056) }
            assertNotNull("the third block still tells the stream", r.stream)
            assertArrayEquals(good.copyOfRange(4056, 4096), r.stream)
        }
    }

    @Test fun longestName_fits_andOneMoreIsRefused() {
        val long = "ä".repeat(BlobHeader.MAX_PATH_BYTES / 2)
        assertEquals(long, names(store(ByteArray(3), long)).name!!.rel)
        assertTrue(runCatching { store(ByteArray(3), long + "xx") }.isFailure)
    }
}
