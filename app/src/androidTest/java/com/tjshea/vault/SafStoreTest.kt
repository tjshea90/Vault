package com.tjshea.vault

import android.provider.DocumentsContract
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.tjshea.vault.core.BlobHeader
import com.tjshea.vault.core.BlobStore
import com.tjshea.vault.core.KeyFile
import com.tjshea.vault.core.Rand
import com.tjshea.vault.core.RecoveryCode
import com.tjshea.vault.core.Scrambler
import com.tjshea.vault.core.Vault
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.random.Random

/**
 * The tablet's real storage path (SafBlobStore through the Storage Access Framework), run against a folder
 * provider that behaves like Android's own storage (debug builds only: TestTreeProvider).
 */
@RunWith(AndroidJUnit4::class)
class SafStoreTest {
    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext
    private val base = TestTreeProvider.base(ctx)
    private val tree = DocumentsContract.buildTreeDocumentUri(TestTreeProvider.AUTHORITY, TestTreeProvider.ROOT_ID)
    private val code = RecoveryCode.generate()

    @Before fun clean() { base.deleteRecursively(); base.mkdirs() }
    @After fun tearDown() { base.deleteRecursively() }

    private fun store() = SafBlobStore(ctx.contentResolver, tree)

    private fun Vault.content(path: String): ByteArray {
        val out = ByteArrayOutputStream()
        exportTo(entry(path)!!, out)
        return out.toByteArray()
    }

    private fun stored(dir: File) = dir.listFiles()!!.filter { !it.name.startsWith(".") && it.isFile }

    @Test fun folderShowsNothingReadable_andEverythingComesBack() {
        val v = Vault.create(store(), code)
        val movie = "SECRETFRAME".repeat(40_000).toByteArray()
        v.importStream("Movies", "holiday clip.mp4", ByteArrayInputStream(movie), movie.size.toLong(), 1_700_000_000_000)
        v.mkdir("", "Taxes")
        assertEquals(setOf(".vk", ".nomedia", BlobStore.DATA_DIR), base.list()!!.toSet())
        val data = File(base, BlobStore.DATA_DIR)
        assertTrue(File(data, ".nomedia").isFile)
        val files = stored(data)
        assertTrue(files.isNotEmpty())
        for (f in files) {
            assertTrue(f.name, f.name.matches(Regex("[0-9a-f]{20}")))
            val raw = String(f.readBytes(), Charsets.ISO_8859_1)
            assertFalse("no name", raw.contains("holiday") || raw.contains("Movies") || raw.contains("Taxes"))
            assertFalse("no content", raw.contains("SECRETFRAME"))
        }
        val again = Vault.openWithCode(store(), code)
        assertArrayEquals(movie, again.content("Movies/holiday clip.mp4"))
        assertTrue(again.isDir("Taxes"))
    }

    @Test fun renameAndMove_surviveAReopen() {
        val v = Vault.create(store(), code)
        val b = Random(4).nextBytes(150_000)
        v.importStream("", "a.bin", ByteArrayInputStream(b), b.size.toLong(), 0)
        v.mkdir("", "Box")
        v.rename("a.bin", "b.bin")
        v.move(listOf("b.bin"), "Box")
        val again = Vault.openWithCode(store(), code)
        assertArrayEquals(b, again.content("Box/b.bin"))
        assertEquals(null, again.entry("a.bin"))
        assertTrue(File(base, BlobStore.DATA_DIR).listFiles()!!.none { it.name.startsWith(BlobStore.TEMP_PREFIX) })
    }

    /** What 1.0.3 left on the tablet: files in the folder itself, only their start scrambled. */
    @Test fun filesFrom103_areFound_movedIntoTheHiddenFolder_andFullyScrambled() {
        val v = Vault.create(store(), code)
        val kf = KeyFile.parse(File(base, KeyFile.NAME).readBytes())
        val movie = "OLDMOVIE".repeat(50_000).toByteArray()
        val iv = Rand.bytes(16)
        val h = BlobHeader(false, kf.salt, iv, "Old/film.mp4", 1_600_000_000_000, full = false).bytes(v.keys.enc)
        val content = movie.copyOf().also { Scrambler(v.keys.enc, iv, it.size.toLong(), full = false).apply(0, it, 0, it.size) }
        val name = Rand.hex(10)
        File(base, name).writeBytes(h + content)

        val r = Vault.openWithCode(store(), code)
        assertArrayEquals(movie, r.content("Old/film.mp4"))
        assertEquals(listOf(name), r.unmoved())
        assertEquals(1, r.tidy(r.unmoved()))
        assertTrue(File(base, "${BlobStore.DATA_DIR}/$name").isFile)
        assertEquals(setOf(".vk", ".nomedia", BlobStore.DATA_DIR), base.list()!!.toSet())
        assertEquals(Vault.Upkeep.DID_ONE, r.upgradeOne())
        assertEquals(Vault.Upkeep.NOTHING_LEFT, r.upgradeOne())
        assertArrayEquals(movie, r.content("Old/film.mp4"))
        val left = stored(File(base, BlobStore.DATA_DIR))
        assertEquals(1, left.size)
        assertFalse(String(left[0].readBytes(), Charsets.ISO_8859_1).contains("OLDMOVIE"))
        assertArrayEquals(movie, Vault.openWithCode(store(), code).content("Old/film.mp4"))
    }

    @Test fun aDamagedKeyFile_isRebuiltFromTheStoredFiles() {
        val v = Vault.create(store(), code)
        val b = Random(9).nextBytes(5000)
        v.importStream("", "n.txt", ByteArrayInputStream(b), b.size.toLong(), 0)
        File(base, KeyFile.NAME).writeBytes(ByteArray(10))
        val again = Vault.openWithCode(store(), code)
        assertArrayEquals(b, again.content("n.txt"))
        assertEquals(60, File(base, KeyFile.NAME).length())
    }

    /** Encrypted folders (1.3.0) on this kind of storage: made from a normal one, cut off, gone on with, moved, renamed, turned off. */
    @Test fun anEncryptedFolder_survivesReopening_andComesBack() {
        val pw = "horse battery staple"; val pw2 = "another long password"
        fun c(s: String) = s.toCharArray()
        val want = LinkedHashMap<String, ByteArray>()
        val v = Vault.create(store(), code)
        fun add(d: String, n: String, size: Int) { val b = ("ZEBRASECRET$n".toByteArray() + Random(size).nextBytes(size)); v.importStream(d, n, ByteArrayInputStream(b), b.size.toLong(), 1_600_000_000_000); want["$d/$n"] = b }
        for (i in 1..6) add("Docs/Private", "zebra $i.pdf", 30_000 * i)
        add("Docs/Private/Zebra deep", "zebra notes.txt", 100)
        add("Docs", "plain.txt", 500)
        val outside = stored(File(base, BlobStore.DATA_DIR)).associate { it.name to it.readBytes().toList() }.filterKeys { it == v.entry("Docs/plain.txt")!!.blob }
        fun same(x: Vault, from: String = "Docs/Private", to: String = from) { for ((p, b) in want) assertArrayEquals(p, b, x.content(if (p.startsWith("$from/")) to + p.substring(from.length) else p)) }

        val b = v.boxes.convert("Docs/Private", c(pw), c(pw))
        var n = 0
        assertTrue("stopped in the middle", v.boxes.encryptRest(b, com.tjshea.vault.core.BoxWork({ n++ }, {}, { n > 3 })).cancelled)
        same(v)
        // Opened again, as after a kill: both kinds of files are there, and the rest is encrypted.
        val v2 = Vault.openWithCode(store(), code)
        val b2 = v2.boxes.at("Docs/Private")!!
        assertFalse(v2.boxes.open(b2, c(pw2)))
        assertTrue(v2.boxes.open(b2, c(pw)))
        same(v2)
        val r = v2.boxes.encryptRest(b2)
        assertTrue(r.failed.toString(), r.finished)
        same(v2)
        for (f in stored(File(base, BlobStore.DATA_DIR))) assertFalse(String(f.readBytes(), Charsets.ISO_8859_1).contains("ZEBRASECRET1"))
        assertTrue(v2.boxes.changePassword(b2, c(pw), c(pw2), c(pw2)))
        assertEquals("Papers", v2.rename("Docs", "Papers"))
        v2.rename("Papers/Private", "Secret")

        val v3 = Vault.openWithCode(store(), code)
        val b3 = v3.boxes.at("Papers/Secret")!!
        assertEquals(emptyList<String>(), v3.search("zebra").map { it.path })
        assertFalse(v3.boxes.open(b3, c(pw)))
        assertTrue(v3.boxes.open(b3, c(pw2)))
        for ((p, x) in want) assertArrayEquals(p, x, v3.content(p.replace("Docs/Private", "Papers/Secret").replace("Docs/", "Papers/")))
        assertEquals(1, v3.move(listOf("Papers/Secret/zebra 1.pdf"), "Papers"))
        assertEquals(3, v3.entry("Papers/zebra 1.pdf")!!.fmt)
        val off = v3.boxes.turnOff(b3)
        assertTrue(off.failed.toString(), off.finished)

        val v4 = Vault.openWithCode(store(), code)
        assertTrue(v4.boxes.list().isEmpty())
        for ((p, x) in want) assertArrayEquals(p, x, v4.content(if (p.endsWith("zebra 1.pdf")) "Papers/zebra 1.pdf" else p.replace("Docs/Private", "Papers/Secret").replace("Docs/", "Papers/")))
        assertTrue("the file outside keeps its stored content", outside.isNotEmpty() && outside.all { (k, x) -> File(File(base, BlobStore.DATA_DIR), k).readBytes().toList().take(500) == x.take(500) })
        assertTrue(File(base, BlobStore.DATA_DIR).listFiles()!!.none { it.name.startsWith(BlobStore.TEMP_PREFIX) })
    }

    /** 1.1.0: what Tj moves into the vault folder with File Manager+ is hidden when Vault opens (copied in here). */
    @Test fun foldersPutInTheVaultFolder_areHidden_throughThePicker() {
        val v = Vault.create(store(), code)
        File(base, "Trip/Day 1").mkdirs()
        File(base, "Trip/a.jpg").writeBytes(Random(1).nextBytes(40_000))
        File(base, "Trip/Day 1/b.mp4").writeBytes(Random(2).nextBytes(1_500_000))
        File(base, "Empty").mkdirs()
        val r = v.takeInbox("", System.currentTimeMillis() + 1000)
        assertEquals(r.failed.toString(), 2, r.files)
        assertEquals(setOf(".vk", ".nomedia", BlobStore.DATA_DIR), base.list()!!.toSet())
        assertArrayEquals(Random(2).nextBytes(1_500_000), v.content("Trip/Day 1/b.mp4"))
        val again = Vault.openWithCode(store(), code)
        assertArrayEquals(Random(1).nextBytes(40_000), again.content("Trip/a.jpg"))
        assertTrue(again.isDir("Empty"))
    }
}
