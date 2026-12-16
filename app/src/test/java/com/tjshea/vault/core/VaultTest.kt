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
        val names = dir.list()!!.toList()
        assertTrue(".nomedia written", ".nomedia" in names)
        for (f in dir.listFiles()!!) {
            if (!f.name.startsWith(".")) assertTrue("random name: ${f.name}", f.name.matches(Regex("[0-9a-f]{20}")))
            val bytes = f.readBytes()
            val text = String(bytes, Charsets.ISO_8859_1)
            assertFalse("name leaked in ${f.name}", text.contains("holiday") || text.contains("Secret"))
            assertFalse("JFIF header readable", text.contains("JFIF"))
        }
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
        try { v.importStream("", "z", ByteArrayInputStream(data(10)), 10, 0) { true }.let { } } catch (_: IOException) {}
        val cancelled = runCatching { v.importStream("", "c", ByteArrayInputStream(data(10)), 10, 0, cancelled = { true }) }
        assertTrue(cancelled.exceptionOrNull() is CancelledException)
        assertEquals(listOf<String>(), dir.list()!!.filter { !it.startsWith(".") })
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
        assertEquals(1, dir.listFiles()!!.count { !it.name.startsWith(".") })
        val again = Vault.openWithCode(FileBlobStore(dir), code)
        assertArrayEquals(fresh, again.content("note.txt"))
    }

    @Test fun writeRecoveryFixture() {
        val target = System.getProperty("vault.fixtureDir") ?: return
        val dir = File(target, "vault").apply { deleteRecursively(); mkdirs() }
        val expected = File(target, "expected").apply { deleteRecursively(); mkdirs() }
        val v = Vault.create(FileBlobStore(dir), code)
        val files = mapOf("Movies/clip.mp4" to data(150_000, 7), "notes.txt" to "hello vault".toByteArray(), "Docs/Tax/empty.bin" to ByteArray(0))
        for ((p, b) in files) {
            v.add(parentOf(p), p.substringAfterLast('/'), b)
            File(expected, p).apply { parentFile.mkdirs(); writeBytes(b) }
        }
        v.mkdir("", "Empty folder"); File(expected, "Empty folder").mkdirs()
        File(target, "code.txt").writeText(RecoveryCode.format(code))
    }
}
