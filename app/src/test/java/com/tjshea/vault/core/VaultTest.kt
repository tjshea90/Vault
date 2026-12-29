package com.tjshea.vault.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import kotlin.random.Random

class VaultTest {
    @get:Rule val tmp = TemporaryFolder()

    private val code = RecoveryCode.generate()

    private fun data(n: Int, seed: Int = n): ByteArray = Random(seed).nextBytes(n)

    private fun Vault.add(dir: String, name: String, bytes: ByteArray): Entry =
        importStream(dir, name, ByteArrayInputStream(bytes), bytes.size.toLong(), 1_700_000_000_000)

    private fun Vault.content(path: String): ByteArray {
        val e = entry(path) ?: error("missing $path")
        val out = ByteArrayOutputStream()
        exportTo(e, out)
        return out.toByteArray()
    }

    private fun newVault(dir: File = tmp.newFolder("vault")): Vault = Vault.create(FileBlobStore(dir), code)

    @Test fun importThenReadBack_exactBytes_andRandomAccess() {
        val v = newVault()
        val big = data(300_000)
        v.add("", "movie.mp4", big)
        assertArrayEquals(big, v.content("movie.mp4"))
        // Random reads anywhere, across the scrambled edge, like a player seeking.
        v.reader(v.entry("movie.mp4")!!).use { r ->
            for (pos in listOf(0L, 1L, 65_530L, 65_536L, 100_000L, 299_990L)) {
                val buf = ByteArray(20)
                val n = r.read(pos, buf, 0, 20)
                assertArrayEquals(big.copyOfRange(pos.toInt(), pos.toInt() + n), buf.copyOf(n))
            }
            assertEquals(-1, r.read(300_000, ByteArray(4), 0, 4))
        }
    }

    @Test fun storedFiles_hideNamesAndHeaders() {
        val dir = tmp.newFolder("v")
        val v = newVault(dir)
        val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte()) + "JFIF".toByteArray() + data(10_000)
        v.mkdir("", "Secret Photos")
        v.add("Secret Photos", "holiday-beach.jpg", jpeg)
        // The folder itself shows nothing a file manager would list by default: only hidden names.
        assertEquals(setOf(".nomedia", ".vk", ".data"), dir.list()!!.toSet())
        val data = File(dir, BlobStore.DATA_DIR)
        assertTrue(".nomedia inside the data folder too", File(data, ".nomedia").isFile)
        val stored = data.listFiles()!!.filter { !it.name.startsWith(".") }
        assertEquals(2, stored.size)
        for (f in stored) {
            assertTrue("random name: ${f.name}", f.name.matches(Regex("[0-9a-f]{20}")))
            val text = String(f.readBytes(), Charsets.ISO_8859_1)
            assertFalse("name leaked in ${f.name}", text.contains("holiday") || text.contains("Secret"))
            assertFalse("JFIF header readable", text.contains("JFIF"))
        }
    }

    /** A file up to 1.25 MiB (most documents and pictures) is scrambled whole. */
    @Test fun smallFiles_areScrambledWhole() {
        val dir = tmp.newFolder("v")
        val v = newVault(dir)
        val text = "Dear diary, this is private. ".repeat(20_000).toByteArray() // about 580 KB
        v.add("", "diary.txt", text)
        val stored = File(dir, BlobStore.DATA_DIR).listFiles()!!.single { !it.name.startsWith(".") }
        val raw = String(stored.readBytes(), Charsets.ISO_8859_1)
        assertFalse("plain text found in the stored file", raw.contains("diary") || raw.contains("private"))
        assertArrayEquals(text, v.content("diary.txt"))
    }

    @Test fun fullScrambler_isOneKeystream_readableFromAnyByte() {
        val key = Rand.bytes(32); val iv = Rand.bytes(16)
        val plain = data(200_000, 9)
        val once = plain.copyOf().also { Scrambler(key, iv, it.size.toLong(), full = true).apply(0, it, 0, it.size) }
        val c = javax.crypto.Cipher.getInstance("AES/CTR/NoPadding")
        c.init(javax.crypto.Cipher.ENCRYPT_MODE, javax.crypto.spec.SecretKeySpec(key, "AES"), javax.crypto.spec.IvParameterSpec(iv))
        assertArrayEquals("same as one AES-CTR pass", c.doFinal(plain), once)
        val s = Scrambler(key, iv, plain.size.toLong(), full = true)
        val rnd = Random(4)
        repeat(300) {
            val pos = rnd.nextInt(plain.size)
            val len = minOf(rnd.nextInt(1, 5000), plain.size - pos)
            val buf = once.copyOfRange(pos, pos + len)
            s.apply(pos.toLong(), buf, 0, len)
            assertArrayEquals("at $pos", plain.copyOfRange(pos, pos + len), buf)
        }
        // A v1 file's first 64 KB used the very same keystream.
        val v1 = plain.copyOf().also { Scrambler(key, iv, it.size.toLong(), full = false).apply(0, it, 0, it.size) }
        assertArrayEquals(once.copyOf(Scrambler.SCRAMBLE_LEN), v1.copyOf(Scrambler.SCRAMBLE_LEN))
        assertArrayEquals(plain.copyOfRange(Scrambler.SCRAMBLE_LEN, plain.size), v1.copyOfRange(Scrambler.SCRAMBLE_LEN, plain.size))
        // The counter carries across all 16 bytes.
        assertArrayEquals(ByteArray(16), Scrambler.counterAt(ByteArray(16) { -1 }, 1))
        assertArrayEquals(ByteArray(16).also { it[14] = 1; it[15] = 0 }, Scrambler.counterAt(ByteArray(16).also { it[15] = -1 }, 1))
    }

    /** A file as 1.0.3 wrote it: v1 header, only the first 64 KB scrambled, in the vault folder itself. */
    private fun writeV1(dir: File, v: Vault, path: String, bytes: ByteArray, modified: Long = 1_600_000_000_000): String {
        val kf = KeyFile.parse(File(dir, KeyFile.NAME).readBytes())
        val iv = Rand.bytes(16)
        val h = BlobHeader(false, kf.salt, iv, path, modified, full = false).bytes(v.keys.enc)
        val content = bytes.copyOf().also { Scrambler(v.keys.enc, iv, it.size.toLong(), full = false).apply(0, it, 0, it.size) }
        val name = Rand.hex(10)
        File(dir, name).writeBytes(h + content)
        return name
    }

    @Test fun filesFrom103_stillOpen_thenAreMovedAndFullyScrambled() {
        val dir = tmp.newFolder("v")
        val v = newVault(dir)
        val movie = "MOVIEFRAME".repeat(30_000).toByteArray()
        val old = writeV1(dir, v, "Movies/old.mp4", movie)
        val small = data(100, 5)
        writeV1(dir, v, "small.bin", small)
        val r = Vault.openWithKeys(FileBlobStore(dir), v.keys)
        assertArrayEquals(movie, r.content("Movies/old.mp4"))
        assertArrayEquals(small, r.content("small.bin"))
        assertEquals(2, r.olderFormat().size)
        // Moved into the hidden folder, same names, still readable.
        assertEquals(2, r.tidy(r.unmoved()))
        assertTrue(File(dir, "${BlobStore.DATA_DIR}/$old").isFile)
        assertEquals(setOf(".nomedia", ".vk", ".data"), dir.list()!!.toSet())
        assertArrayEquals(movie, r.content("Movies/old.mp4"))
        // Re-stored one at a time, then nothing left.
        assertEquals(Vault.Upkeep.DID_ONE, r.upgradeOne())
        assertEquals(Vault.Upkeep.DID_ONE, r.upgradeOne())
        assertEquals(Vault.Upkeep.NOTHING_LEFT, r.upgradeOne())
        assertEquals(0, r.olderFormat().size)
        assertArrayEquals(movie, r.content("Movies/old.mp4"))
        assertEquals(3, r.entry("Movies/old.mp4")!!.fmt)
        assertArrayEquals(small, r.content("small.bin"))
        assertEquals(1_600_000_000_000, r.entry("Movies/old.mp4")!!.modified)
        val stored = File(dir, BlobStore.DATA_DIR).listFiles()!!.filter { !it.name.startsWith(".") }
        assertEquals("old copies removed", 2, stored.size)
        for (f in stored) assertFalse(String(f.readBytes(), Charsets.ISO_8859_1).contains("MOVIEFRAME"))
        // And after a restart, with the cache and without it.
        val again = Vault.openWithCode(FileBlobStore(dir), code, r.cacheBytes())
        assertArrayEquals(movie, again.content("Movies/old.mp4"))
        assertEquals(0, again.olderFormat().size)
        assertEquals(0, Vault.openWithCode(FileBlobStore(dir), code).olderFormat().size)
    }

    @Test fun upgrade_stoppedPartWay_leavesTheOldCopyWhole() {
        val dir = tmp.newFolder("v")
        val v = newVault(dir)
        val movie = data(700_000, 3)
        writeV1(dir, v, "m.mp4", movie)
        v.load(null)
        var calls = 0
        assertEquals(Vault.Upkeep.STOPPED, v.upgradeOne { ++calls > 2 })
        assertTrue("no unfinished copy left", File(dir, BlobStore.DATA_DIR).listFiles().orEmpty().none { it.name.startsWith(BlobStore.TEMP_PREFIX) })
        assertEquals(1, v.olderFormat().size)
        assertArrayEquals(movie, v.content("m.mp4"))
    }

    @Test fun upgrade_followsARenameMadeWhileItCopies() {
        val dir = tmp.newFolder("v")
        val v = newVault(dir)
        val movie = data(500_000, 8)
        writeV1(dir, v, "a.mp4", movie)
        v.load(null)
        var renamed = false
        assertEquals(Vault.Upkeep.DID_ONE, v.upgradeOne { if (!renamed) { renamed = true; v.rename("a.mp4", "b.mp4") }; false })
        assertNull(v.entry("a.mp4"))
        assertArrayEquals(movie, v.content("b.mp4"))
        assertEquals(3, v.entry("b.mp4")!!.fmt)
        assertArrayEquals(movie, Vault.openWithCode(FileBlobStore(dir), code).content("b.mp4"))
    }

    @Test fun upgrade_cutOffBeforeTheOldCopyWasRemoved_showsOne_thenRemovesTheOther() {
        val dir = tmp.newFolder("v")
        val v = newVault(dir)
        val bytes = data(90_000, 6)
        writeV1(dir, v, "x.bin", bytes, modified = 5)
        // The new copy, as the upgrade writes it, beside the old one.
        v.importStream("", "x.bin", ByteArrayInputStream(bytes), bytes.size.toLong(), 5)
        val r = Vault.openWithKeys(FileBlobStore(dir), v.keys)
        assertEquals(1, r.count())
        assertEquals(3, r.entry("x.bin")!!.fmt)
        assertEquals(Vault.Upkeep.DID_ONE, r.upgradeOne())
        assertEquals(Vault.Upkeep.NOTHING_LEFT, r.upgradeOne())
        assertEquals(1, File(dir, BlobStore.DATA_DIR).listFiles()!!.count { !it.name.startsWith(".") } + dir.listFiles()!!.count { !it.name.startsWith(".") })
        assertArrayEquals(bytes, r.content("x.bin"))
    }

    @Test fun aCopyCutOffByACrash_neverShowsAsAFile_andIsCleanedUpLater() {
        val dir = tmp.newFolder("v")
        val v = newVault(dir)
        v.add("", "keep.txt", data(10))
        val data = File(dir, BlobStore.DATA_DIR)
        val oldTemp = File(data, BlobStore.TEMP_PREFIX + Rand.hex(10)).apply { writeBytes(data(5000)); setLastModified(System.currentTimeMillis() - 2 * 3600_000L) }
        val newTemp = File(data, BlobStore.TEMP_PREFIX + Rand.hex(10)).apply { writeBytes(data(5000)) }
        val r = Vault.openWithKeys(FileBlobStore(dir), v.keys)
        assertEquals(1, r.count())
        assertEquals(0, r.unreadable)
        assertFalse("old unfinished copy removed", oldTemp.exists())
        assertTrue("a copy that may still be running is left alone", newTemp.exists())
    }

    @Test fun aRenameCutOffByAPowerLoss_keepsTheContent_andTheNameWhenKnown() {
        val dir = tmp.newFolder("v")
        val v = newVault(dir)
        val bytes = data(150_000, 2)
        v.add("Private", "clip.mp4", bytes)
        val cache = v.cacheBytes()
        val blob = File(dir, BlobStore.DATA_DIR).listFiles()!!.single { !it.name.startsWith(".") }
        // The name part of the footer half-written: garbage from its byte 56 to 1000.
        val at = blob.length() - BlobFooter.SIZE
        java.io.RandomAccessFile(blob, "rw").use { f -> f.seek(at + 56); f.write(Rand.bytes(944)) }
        val withCache = Vault.openWithKeys(FileBlobStore(dir), v.keys, cache)
        assertArrayEquals("name back from the app's index", bytes, withCache.content("Private/clip.mp4"))
        // Repaired on disk: opens cleanly now, even without the index.
        val fresh = Vault.openWithKeys(FileBlobStore(dir), v.keys)
        assertArrayEquals(bytes, fresh.content("Private/clip.mp4"))
        assertEquals(0, fresh.unreadable)
        // With no index at all (the app was reinstalled), the file still comes back, under Recovered files.
        java.io.RandomAccessFile(blob, "rw").use { f -> f.seek(at + 56); f.write(Rand.bytes(944)) }
        val bare = Vault.openWithCode(FileBlobStore(dir), code)
        assertArrayEquals(bytes, bare.content("${Vault.RECOVERED}/${blob.name}"))
    }

    @Test fun aDamagedKeyFile_isRebuilt_withTheCodeOrThePin() {
        val dir = tmp.newFolder("v")
        val v = newVault(dir)
        v.add("", "a", data(10))
        File(dir, KeyFile.NAME).writeBytes(ByteArray(0)) // cut off while written
        val byPin = Vault.openWithKeys(FileBlobStore(dir), v.keys)
        assertArrayEquals(data(10), byPin.content("a"))
        assertNotNull(KeyFile.parseOrNull(File(dir, KeyFile.NAME).readBytes()))
        File(dir, KeyFile.NAME).writeBytes(Rand.bytes(7))
        assertArrayEquals(data(10), Vault.openWithCode(FileBlobStore(dir), code).content("a"))
        File(dir, KeyFile.NAME).writeBytes(ByteArray(0))
        try { Vault.openWithCode(FileBlobStore(dir), RecoveryCode.generate()); fail("wrong code accepted") } catch (_: WrongCodeException) {}
        try { Vault.create(FileBlobStore(dir), RecoveryCode.generate()); fail("a new vault over an old one") } catch (_: IOException) {}
    }

    @Test fun anIndexFrom103_isStillUsed() {
        val dir = tmp.newFolder("v")
        val v = newVault(dir)
        val bytes = data(70_000, 1)
        val name = writeV1(dir, v, "old.bin", bytes)
        val f = File(dir, name)
        val line = "$name\t${f.length()}\t${f.lastModified()}\t0\t1\t${bytesToHex(Rand.bytes(16))}\tfrom-cache.bin\n"
        val r = Vault.openWithKeys(FileBlobStore(dir), v.keys, Gcm.sealPacked(v.keys.enc, line.toByteArray()))
        assertNotNull("the 7-field line was used", r.entry("from-cache.bin"))
        assertEquals(1, r.entry("from-cache.bin")!!.fmt)
    }

    @Test fun recovery_afterAppDataIsWiped_withTheCodeOnly() {
        val dir = tmp.newFolder("shared")
        val a = data(70_000, 1); val b = data(5, 2); val c = ByteArray(0)
        run {
            val v = newVault(dir)
            v.mkdir("", "Movies")
            v.add("Movies", "a.mkv", a)
            v.add("", "b.txt", b)
            v.add("Movies", "empty.dat", c)
            v.mkdir("Movies", "Kept empty")
        }
        // The app is uninstalled: no prefs, no cache, no keys. Only the folder and the code remain.
        val r = Vault.openWithCode(FileBlobStore(dir), RecoveryCode.format(code).lowercase())
        assertArrayEquals(a, r.content("Movies/a.mkv"))
        assertArrayEquals(b, r.content("b.txt"))
        assertArrayEquals(c, r.content("Movies/empty.dat"))
        assertTrue(r.isDir("Movies/Kept empty"))
        assertEquals(0, r.unreadable)
    }

    @Test fun recovery_refusesAWrongCode() {
        val dir = tmp.newFolder("shared")
        newVault(dir).add("", "x", data(10))
        try {
            Vault.openWithCode(FileBlobStore(dir), RecoveryCode.generate())
            fail("a wrong code opened the vault")
        } catch (_: WrongCodeException) {
        }
    }

    @Test fun recovery_worksEvenWhenTheKeyFileIsLost() {
        val dir = tmp.newFolder("shared")
        val a = data(1234)
        newVault(dir).add("Docs", "a.pdf", a).let { }
        File(dir, KeyFile.NAME).delete()
        val r = Vault.openWithCode(FileBlobStore(dir), code)
        assertArrayEquals(a, r.content("Docs/a.pdf"))
        assertTrue("key file rebuilt", File(dir, KeyFile.NAME).isFile)
        try {
            File(dir, KeyFile.NAME).delete()
            Vault.openWithCode(FileBlobStore(dir), RecoveryCode.generate())
            fail("wrong code accepted")
        } catch (_: WrongCodeException) {
        }
    }

    @Test fun openWithKeys_refusesAnotherVaultsFolder() {
        val one = newVault(tmp.newFolder("one"))
        val other = tmp.newFolder("two")
        Vault.create(FileBlobStore(other), RecoveryCode.generate())
        try {
            Vault.openWithKeys(FileBlobStore(other), one.keys)
            fail()
        } catch (_: WrongCodeException) {
        }
    }

    @Test fun renameFolder_movesEverythingInside_andSurvivesReload() {
        val dir = tmp.newFolder("v")
        val v = newVault(dir)
        val a = data(100)
        v.mkdir("", "Old")
        v.add("Old", "a.bin", a)
        v.add("Old/Sub", "b.bin", a)
        val np = v.rename("Old", "New")
        assertEquals("New", np)
        assertNull(v.entry("Old/a.bin"))
        assertArrayEquals(a, v.content("New/a.bin"))
        assertArrayEquals(a, v.content("New/Sub/b.bin"))
        val r = Vault.openWithCode(FileBlobStore(dir), code)
        assertNotNull(r.entry("New/Sub/b.bin"))
        assertNull(r.entry("Old"))
        assertTrue(r.isDir("New/Sub"))
    }

    @Test fun move_copy_delete() {
        val v = newVault()
        val a = data(80_000)
        v.mkdir("", "A"); v.mkdir("", "B")
        v.add("A", "f.bin", a)
        assertEquals(1, v.copy(listOf("A/f.bin"), "B"))
        assertArrayEquals(a, v.content("B/f.bin"))
        assertEquals(1, v.copy(listOf("A/f.bin"), "A"))
        assertNotNull("copy in place gets a number", v.entry("A/f (2).bin"))
        assertEquals(1, v.move(listOf("A"), "B"))
        assertArrayEquals(a, v.content("B/A/f.bin"))
        assertEquals("a folder is never moved into itself", 0, v.move(listOf("B"), "B/A"))
        v.delete(listOf("B/A"))
        assertNull(v.entry("B/A/f.bin"))
        assertArrayEquals(a, v.content("B/f.bin"))
    }

    @Test fun copyFolder_copiesItsTree() {
        val v = newVault()
        v.add("P/Q", "x", data(10, 3)); v.mkdir("P", "Empty")
        v.copy(listOf("P"), "")
        assertArrayEquals(data(10, 3), v.content("P (2)/Q/x"))
        assertTrue(v.isDir("P (2)/Empty"))
    }

    @Test fun sameNames_getNumbers_caseInsensitive() {
        val v = newVault()
        v.add("", "Report.pdf", data(1))
        v.add("", "report.pdf", data(2))
        v.add("", "Report.pdf", data(3))
        assertNotNull(v.entry("Report.pdf"))
        assertNotNull(v.entry("report (2).pdf"))
        assertNotNull(v.entry("Report (3).pdf"))
    }

    @Test fun failedImport_leavesNothingBehind() {
        val dir = tmp.newFolder("v")
        val v = newVault(dir)
        val breaking = object : InputStream() {
            var left = 200_000
            override fun read(): Int = throw IOException()
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (left <= 0) throw IOException("card removed")
                val n = minOf(len, left); left -= n; return n
            }
        }
        try { v.importStream("", "x", breaking, 400_000, 0); fail() } catch (_: IOException) {}
        try { v.importStream("", "y", ByteArrayInputStream(data(10)), 11, 0); fail("short copy accepted") } catch (_: IOException) {}
        try { v.importStream("", "z", ByteArrayInputStream(data(10)), 10, 0, cancelled = { true }) } catch (_: IOException) {}
        val cancelled = runCatching { v.importStream("", "c", ByteArrayInputStream(data(10)), 10, 0, cancelled = { true }) }
        assertTrue(cancelled.exceptionOrNull() is CancelledException)
        assertEquals(listOf<String>(), dir.list()!!.filter { !it.startsWith(".") })
        assertEquals("no stored or unfinished files", listOf(".nomedia"), File(dir, BlobStore.DATA_DIR).list()!!.toList())
        assertEquals(0, v.count())
    }

    @Test fun cache_reloadsWithoutReadingHeaders_andStaysCorrect() {
        val dir = tmp.newFolder("v")
        val v = newVault(dir)
        v.add("D", "a", data(10))
        val cache = v.cacheBytes()
        val r = Vault.openWithKeys(FileBlobStore(dir), v.keys, cache)
        assertArrayEquals(data(10), r.content("D/a"))
        // A cache from another key is ignored, not trusted.
        val r2 = Vault.openWithKeys(FileBlobStore(dir), v.keys, Gcm.sealPacked(ByteArray(32), "junk".toByteArray()))
        assertNotNull(r2.entry("D/a"))
    }

    @Test fun search_findsByName() {
        val v = newVault()
        v.add("x/y", "Birthday Video.mp4", data(3))
        v.add("", "notes.txt", data(3))
        assertEquals(listOf("x/y/Birthday Video.mp4"), v.search("birthday").map { it.path })
        assertEquals(1, v.search("NOTES").size)
    }

    @Test fun sanitize_names() {
        assertEquals("a_b", Vault.sanitizeName("a/b"))
        assertEquals("unnamed", Vault.sanitizeName(".."))
        assertEquals("unnamed", Vault.sanitizeName("   "))
    }

    @Test fun recoveryCode_normalizesWhatPeopleType() {
        val c = RecoveryCode.generate()
        assertEquals(20, c.length)
        assertEquals(c, RecoveryCode.normalize(RecoveryCode.format(c).lowercase()))
        assertEquals(c, RecoveryCode.normalize(" " + RecoveryCode.format(c).replace("-", " ") + " "))
        assertEquals("0000111100001111ABCD", RecoveryCode.normalize("OOOO-IIII-oooo-llll-abcd"))
        assertNull(RecoveryCode.normalize("ABCD"))
        assertNull(RecoveryCode.normalize("ABCD-ABCD-ABCD-ABCD-ABC!"))
    }

    /** Writes a sample vault for the PC recovery script's test in CI (tools/recover_vault.py). */
    @Test fun overwrite_replacesContent_keepsOneStoredFile() {
        val dir = tmp.newFolder("vault")
        val v = newVault(dir)
        v.add("", "note.txt", ByteArray(0))
        val fresh = data(90_000, 7)
        v.overwrite("note.txt", ByteArrayInputStream(fresh), fresh.size.toLong(), 1L)
        assertArrayEquals(fresh, v.content("note.txt"))
        assertEquals(1, File(dir, BlobStore.DATA_DIR).listFiles()!!.count { !it.name.startsWith(".") })
        val again = Vault.openWithCode(FileBlobStore(dir), code)
        assertArrayEquals(fresh, again.content("note.txt"))
    }

    @Test fun writeRecoveryFixture() {
        val target = System.getProperty("vault.fixtureDir") ?: return
        val dir = File(target, "vault").apply { deleteRecursively(); mkdirs() }
        val expected = File(target, "expected").apply { deleteRecursively(); mkdirs() }
        val v = Vault.create(FileBlobStore(dir), code)
        val H = BlobFooter.HEAD; val T = BlobFooter.TAIL
        fun expect(p: String, b: ByteArray) = File(expected, p).apply { parentFile.mkdirs(); writeBytes(b) }
        val files = mapOf(
            "Movies/clip.mp4" to data(150_000, 7), "notes.txt" to "hello vault".toByteArray(), "Docs/Tax/empty.bin" to ByteArray(0),
            "Movies/long film.mkv" to data(H + T + 77_777, 11),
        )
        for ((p, b) in files) {
            v.add(parentOf(p), p.substringAfterLast('/'), b)
            expect(p, b)
        }
        v.mkdir("", "Empty folder"); File(expected, "Empty folder").mkdirs()
        // Moved in by renaming (1.1.0), big (its backup dropped) and small (its backup kept).
        for ((name, n) in listOf("moved big.mp4" to H + T + 4321, "moved small.txt" to 700)) {
            val src = File(target, "src-$name").apply { writeBytes(data(n, n)) }
            assertNotNull(v.adopt("Moved", name, 1_650_000_000_000, n.toLong()) { v.store.moveInFile(src.path, it) })
            expect("Moved/$name", data(n, n))
        }
        // Moves cut off: after the backup (no footer yet), and while the start and end were being scrambled.
        for ((step, n) in listOf(2 to H + 999, 4 to H + T + 31)) {
            val src = File(target, "src-cut$step").apply { writeBytes(data(n, step)) }
            v.crashAt = step
            try { v.adopt("Cut", "cut at $step.bin", 5, n.toLong()) { v.store.moveInFile(src.path, it) }; fail() } catch (_: Vault.Crash) {}
            v.crashAt = 0
            expect("Cut/cut at $step.bin", data(n, step))
        }
        // A file that grew between being listed and being moved, cut off right after the move.
        run {
            val n = 9000
            val src = File(target, "src-grew").apply { writeBytes(data(n, 21)) }
            v.crashAt = 1
            try { v.adopt("Cut", "grew.bin", 5, 4000) { v.store.moveInFile(src.path, it) }; fail() } catch (_: Vault.Crash) {}
            v.crashAt = 0
            expect("Cut/grew.bin", data(n, 21))
        }
        // A checked copy cut off before its rename (under its temporary name).
        run {
            val b = data(5000, 22)
            v.add("Kept", "temp.bin", b)
            val f = File(dir, BlobStore.DATA_DIR).listFiles()!!.single { it.name == v.entry("Kept/temp.bin")!!.blob }
            f.renameTo(File(f.parentFile, BlobStore.TEMP_PREFIX + f.name))
            expect("Kept/temp.bin", b)
        }
        // One file as 1.0.3 kept it (in the folder itself, only its start scrambled) and one as 1.0.4 (whole AES).
        val old = data(200_000, 9)
        writeV1(dir, v, "Old/from-103.bin", old)
        expect("Old/from-103.bin", old)
        val kf = KeyFile.parse(File(dir, KeyFile.NAME).readBytes())
        val v2 = data(300_000, 12)
        val iv = Rand.bytes(16)
        File(File(dir, BlobStore.DATA_DIR), Rand.hex(10)).writeBytes(
            BlobHeader(false, kf.salt, iv, "Old/from-104.bin", 5, full = true).bytes(v.keys.enc) +
                v2.copyOf().also { Scrambler(v.keys.enc, iv, it.size.toLong(), full = true).apply(0, it, 0, it.size) })
        expect("Old/from-104.bin", v2)
        // Put in the folder with a file manager, not hidden yet: plain, copied as it is.
        File(dir, "Dropped/loose.txt").apply { parentFile.mkdirs(); writeText("not hidden yet") }
        expect("Not yet hidden/Dropped/loose.txt", "not hidden yet".toByteArray())
        File(target, "code.txt").writeText(RecoveryCode.format(code))
        // Encrypted folders (1.3.0) with the real password step: two open with the passwords in passwords.txt. What they hold is
        // also listed in expected-locked, so that a run without passwords can be checked to restore everything else and none of it.
        Kdf.quickForTests = false
        fun expectBoxed(p: String, b: ByteArray) = expect(p, b)
        val one = v.boxes.create("Docs", "Money", "Größe 42 und mehr".toCharArray(), "Größe 42 und mehr".toCharArray())
        val two = v.boxes.create("", "Private", "another password".toCharArray(), "another password".toCharArray())
        val first = BoxFile.SEG - BoxFile.HEAD - BoxFile.TAG
        for ((p, n) in listOf("Docs/Money/Tax/2025.pdf" to 200_001, "Docs/Money/none.txt" to 0, "Docs/Money/edge.bin" to first, "Docs/Money/edge2.bin" to first + BoxFile.SEG - BoxFile.TAG, "Private/one.jpg" to 1, "Private/new name.bin" to 70_000)) {
            v.add(parentOf(p), p.substringAfterLast('/').replace("new name", "old name"), data(n, n + 3))
            expectBoxed(p, data(n, n + 3))
        }
        v.mkdir("Private", "Empty too"); File(expected, "Private/Empty too").mkdirs()
        v.rename("Private/old name.bin", "new name.bin")
        fun file(p: String) = File(File(dir, BlobStore.DATA_DIR), v.entry(p)!!.blob!!)
        // Header blocks destroyed: one of three each time, never the one with the newest name.
        java.io.RandomAccessFile(file("Private/new name.bin"), "rw").use { it.seek(8192); it.write(ByteArray(4096)) }
        java.io.RandomAccessFile(file("Private/one.jpg"), "rw").use { it.seek(4096); it.write(ByteArray(4096)) }
        // Finished, but cut off before it got its name.
        file("Docs/Money/edge.bin").let { it.renameTo(File(it.parentFile, BlobStore.TEMP_PREFIX + it.name)) }
        // Encrypting that was cut off: one file still stored the normal way, one stored both ways.
        v.mkdir("", "Half"); v.add("Half", "both.bin", data(3000, 31)); v.add("Half", "plain.bin", data(4000, 32))
        val both = file("Half/both.bin"); val bothBytes = both.readBytes()
        val half = v.boxes.convert("Half", "another password".toCharArray(), "another password".toCharArray())
        v.boxes.encryptRest(half, BoxWork(progress = { v.boxes.close(half) })) // stops at its first file
        assertTrue(v.boxes.open(half, "another password".toCharArray()))
        v.boxes.encryptRest(half); both.writeBytes(bothBytes)
        expectBoxed("Half/both.bin", data(3000, 31)); expectBoxed("Half/plain.bin", data(4000, 32))
        File(target, "passwords.txt").writeText("not this one\nGröße 42 und mehr\nanother password\n")
        assertEquals(3, v.boxes.list().size); assertTrue(one.isOpen && two.isOpen)
    }

    @Test fun scrambleSpeed_isMeasured() {
        val mbs = Vault.scrambleSpeed()
        assertTrue("speed $mbs", mbs > 1.0)
        println("light unscrambling on this machine: ${"%.0f".format(mbs)} MB/s")
    }
}
