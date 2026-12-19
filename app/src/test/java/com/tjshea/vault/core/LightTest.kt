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
import kotlin.random.Random

/** 1.1.0: the light format (v3), moving files in by renaming them, and the vault folder's inbox. */
class LightTest {
    @get:Rule val tmp = TemporaryFolder()

    private val code = RecoveryCode.generate()
    private val H = BlobFooter.HEAD
    private val T = BlobFooter.TAIL

    private fun data(n: Int, seed: Int = n): ByteArray = Random(seed).nextBytes(n)

    private fun Vault.content(path: String): ByteArray {
        val out = ByteArrayOutputStream()
        exportTo(entry(path) ?: error("missing $path"), out)
        return out.toByteArray()
    }

    private fun stored(dir: File) = File(dir, BlobStore.DATA_DIR).listFiles()!!.filter { !it.name.startsWith(".") }
    private fun working(dir: File) = (File(dir, BlobStore.DATA_DIR).listFiles()!!.toList() + dir.listFiles()!!.toList())
        .filter { it.name.startsWith(BlobStore.MOVING_PREFIX) || it.name.startsWith(BlobStore.JOURNAL_PREFIX) || it.name.startsWith(BlobStore.TEMP_PREFIX) }

    private val sizes = listOf(0, 1, 100, 1000, 2047, 2048, 5000, 65_536, H - 1, H, H + 1, H + 1000, H + T - 1, H + T, H + T + 1, H + T + 70_001, 3 * H + 12_345)

    @Test fun scrambler_coversOnlyTheStartAndTheEnd_andIsItsOwnInverse() {
        val key = Rand.bytes(32); val iv = Rand.bytes(16)
        for (n in sizes) {
            val plain = data(n, 3)
            val s = LightScrambler.of(key, iv, n.toLong())
            val once = plain.copyOf().also { s.apply(0, it, 0, it.size) }
            val h = BlobFooter.head(n.toLong()).toInt()
            val t = BlobFooter.tail(n.toLong()).toInt()
            assertEquals("middle as it is ($n)", plain.copyOfRange(h, n - t).toList(), once.copyOfRange(h, n - t).toList())
            if (h >= 64) assertFalse("start scrambled ($n)", plain.copyOf(64).contentEquals(once.copyOf(64)))
            if (t >= 64) assertFalse("end scrambled ($n)", plain.copyOfRange(n - 64, n).contentEquals(once.copyOfRange(n - 64, n)))
            // Read back in random pieces, as a player seeks.
            val rnd = Random(n)
            repeat(60) {
                if (n == 0) return@repeat
                val pos = rnd.nextInt(n)
                val len = minOf(rnd.nextInt(1, 300_000), n - pos)
                val buf = once.copyOfRange(pos, pos + len)
                s.apply(pos.toLong(), buf, 0, len)
                assertArrayEquals("$n at $pos+$len", plain.copyOfRange(pos, pos + len), buf)
            }
        }
    }

    @Test fun lightFiles_roundTrip_allSizes_andSurviveReload() {
        val dir = tmp.newFolder("v")
        val v = Vault.create(FileBlobStore(dir), code)
        for (n in sizes) v.importStream("S", "f$n.bin", ByteArrayInputStream(data(n, n + 1)), n.toLong(), 7L)
        val r = Vault.openWithCode(FileBlobStore(dir), code)
        for (n in sizes) {
            val e = r.entry("S/f$n.bin")!!
            assertEquals(3, e.fmt)
            assertEquals(n.toLong(), e.size)
            assertArrayEquals("size $n", data(n, n + 1), r.content("S/f$n.bin"))
        }
        assertEquals(0, r.unreadable)
        // The cache gives the same index without reading the footers.
        val c = Vault.openWithKeys(FileBlobStore(dir), v.keys, r.cacheBytes())
        for (n in sizes) assertArrayEquals(data(n, n + 1), c.content("S/f$n.bin"))
    }

    @Test fun bigFile_showsNothingOfWhatItIs() {
        val dir = tmp.newFolder("v")
        val v = Vault.create(FileBlobStore(dir), code)
        val mp4 = "....ftypisom".toByteArray() + "MOOVBOX".repeat(10) .toByteArray() + data(4 * H, 5) + "TAILINDEX".repeat(100).toByteArray()
        v.importStream("Secret Films", "beach.mp4", ByteArrayInputStream(mp4), mp4.size.toLong(), 1)
        val f = stored(dir).single { it.length() > 1000 }
        val raw = f.readBytes()
        val text = String(raw, Charsets.ISO_8859_1)
        assertFalse(text.contains("ftyp") || text.contains("MOOVBOX") || text.contains("TAILINDEX"))
        assertFalse(text.contains("beach") || text.contains("Secret"))
        assertEquals(mp4.size + BlobFooter.SIZE, raw.size)
        assertArrayEquals(mp4, v.content("Secret Films/beach.mp4"))
    }

    // ------------------------------------------------------------ moving in by renaming

    private fun source(n: Int, seed: Int = n): File = tmp.newFile().apply { writeBytes(data(n, seed)); setLastModified(1_650_000_000_000) }

    @Test fun adopt_movesTheFileIn_withoutCopying_allSizes() {
        val dir = tmp.newFolder("v")
        val v = Vault.create(FileBlobStore(dir), code)
        for (n in sizes) {
            val src = source(n)
            val e = v.adopt("In", "m$n.mkv", src.lastModified(), src.length()) { v.store.moveInFile(src.path, it) }
            assertNotNull("adopted $n", e)
            assertFalse("the original is gone, moved", src.exists())
            assertArrayEquals("size $n", data(n), v.content("In/m$n.mkv"))
            assertEquals(1_650_000_000_000, v.entry("In/m$n.mkv")!!.modified)
        }
        assertTrue("no working files left", working(dir).isEmpty())
        // Stored size: the file plus its footer (small files keep their few-byte backup).
        for (f in stored(dir)) {
            val p = BlobFooter.peek(f.readBytes().let { it.copyOfRange(it.size - BlobFooter.SIZE, it.size) })!!
            assertEquals(p.length + p.backup + BlobFooter.SIZE, f.length())
            assertEquals(0, p.state)
            assertTrue(p.backup == 0 || p.backup < BlobFooter.SIZE)
        }
        val r = Vault.openWithCode(FileBlobStore(dir), code)
        for (n in sizes) assertArrayEquals(data(n), r.content("In/m$n.mkv"))
        assertEquals(0, r.unreadable)
        // Renamed and moved like any other file.
        r.rename("In/m5000.mkv", "renamed.mkv")
        r.copy(listOf("In/m${H + T + 1}.mkv"), "")
        assertArrayEquals(data(5000), Vault.openWithCode(FileBlobStore(dir), code).content("In/renamed.mkv"))
        assertArrayEquals(data(H + T + 1), Vault.openWithCode(FileBlobStore(dir), code).content("m${H + T + 1}.mkv"))
    }

    @Test fun adopt_onAnotherDisk_returnsNull_andChangesNothing() {
        val dir = tmp.newFolder("v")
        val v = Vault.create(FileBlobStore(dir), code)
        val src = source(5000)
        assertNull(v.adopt("", "x", 0, 5000) { false })
        assertTrue(src.exists())
        assertEquals(0, v.count())
        assertTrue(working(dir).isEmpty())
    }

    /** A crash or power cut at every step of a move: the next open finishes it, and the file is whole. */
    @Test fun adopt_cutOffAtAnyStep_isFinishedOnTheNextOpen() {
        for (n in listOf(0, 700, 5000, H + T + 99_999)) for (step in 1..6) {
            val dir = tmp.newFolder("v$n-$step")
            val v = Vault.create(FileBlobStore(dir), code)
            val src = source(n, step)
            v.crashAt = step
            try {
                v.adopt("Films", "f.mp4", 5, src.length()) { v.store.moveInFile(src.path, it) }
                // Steps a small file never reaches (no backup to drop) are not a crash.
                if (step in 2..5 && BlobFooter.head(n.toLong()) + BlobFooter.tail(n.toLong()) >= BlobFooter.SIZE) fail("no crash at $step for $n")
                continue
            } catch (c: Vault.Crash) {
            }
            assertFalse(src.exists())
            val r = Vault.openWithKeys(FileBlobStore(dir), v.keys)
            assertArrayEquals("size $n step $step", data(n, step), r.content("Films/f.mp4"))
            assertTrue("working files cleared ($n, $step)", working(dir).isEmpty())
            assertEquals(0, r.unreadable)
            val again = Vault.openWithCode(FileBlobStore(dir), code)
            assertArrayEquals(data(n, step), again.content("Films/f.mp4"))
        }
    }

    @Test fun adopt_cutOffWhileItsBackupWasWritten_isRedoneFromTheStart() {
        for (cut in listOf("part of the backup", "the backup and part of the footer")) {
            val dir = tmp.newFolder("v-$cut")
            val v = Vault.create(FileBlobStore(dir), code)
            val n = H + 50_000
            val src = source(n, 4)
            v.crashAt = 2 // the backup is written, the footer is not
            try { v.adopt("", "a.bin", 5, n.toLong()) { v.store.moveInFile(src.path, it) } } catch (_: Vault.Crash) {}
            val m = File(dir, BlobStore.DATA_DIR).listFiles()!!.single { it.name.startsWith(BlobStore.MOVING_PREFIX) }
            assertEquals(n.toLong() + H + 50_000, m.length())
            java.io.RandomAccessFile(m, "rw").use { f ->
                if (cut == "part of the backup") f.setLength(n + 123_457L) else { f.seek(f.length()); f.write(Rand.bytes(700)) }
            }
            val r = Vault.openWithKeys(FileBlobStore(dir), v.keys)
            assertArrayEquals(cut, data(n, 4), r.content("a.bin"))
            assertTrue(working(dir).isEmpty())
        }
    }

    /** A file that grew between being listed and being moved: none of it is cut off, whenever the move stops. */
    @Test fun aFileThatGrewBeforeItsMove_keepsAllOfIt() {
        for (step in listOf(1, 2, 3, 0)) {
            val dir = tmp.newFolder("g$step")
            val v = Vault.create(FileBlobStore(dir), code)
            val n = 8000
            val src = source(n, 6)
            v.crashAt = step
            try {
                val e = v.adopt("", "g.bin", 5, 5000) { v.store.moveInFile(src.path, it) } // listed when it had 5000 bytes
                assertNotNull(e)
                assertArrayEquals(data(n, 6), v.content("g.bin"))
            } catch (_: Vault.Crash) {
                val r = Vault.openWithKeys(FileBlobStore(dir), v.keys)
                assertArrayEquals("crash at $step", data(n, 6), r.content("g.bin"))
            }
            assertTrue(working(dir).isEmpty())
        }
    }

    @Test fun aMoveThatNeverHappened_leavesNoNote() {
        val dir = tmp.newFolder("v")
        val v = Vault.create(FileBlobStore(dir), code)
        val src = source(10)
        assertNull(v.adopt("", "x", 0, 10) { throw java.io.IOException("refused") })
        // A note left by a crash right after it was written: removed at the next open.
        File(File(dir, BlobStore.DATA_DIR), BlobStore.JOURNAL_PREFIX + Rand.hex(10)).writeBytes(Rand.bytes(60))
        Vault.openWithKeys(FileBlobStore(dir), v.keys)
        assertTrue(working(dir).isEmpty())
        assertTrue(src.exists())
    }

    @Test fun aMovedFileWithItsNoteLost_comesBackUnderRecoveredFiles() {
        val dir = tmp.newFolder("v")
        val v = Vault.create(FileBlobStore(dir), code)
        val n = 3000
        val src = source(n, 2)
        v.crashAt = 1
        try { v.adopt("", "a.bin", 5, n.toLong()) { v.store.moveInFile(src.path, it) } } catch (_: Vault.Crash) {}
        File(dir, BlobStore.DATA_DIR).listFiles()!!.single { it.name.startsWith(BlobStore.JOURNAL_PREFIX) }.delete()
        val r = Vault.openWithKeys(FileBlobStore(dir), v.keys)
        val e = r.children(Vault.RECOVERED).single()
        assertArrayEquals(data(n, 2), r.content(e.path))
    }

    /** A copy written and checked but cut off before its rename is kept (the original may already be deleted). */
    @Test fun aCheckedCopyCutOffBeforeItsRename_isKept() {
        val dir = tmp.newFolder("v")
        val v = Vault.create(FileBlobStore(dir), code)
        v.importStream("D", "kept.bin", ByteArrayInputStream(data(9000, 1)), 9000, 3)
        val f = stored(dir).single()
        val t = File(f.parentFile, BlobStore.TEMP_PREFIX + f.name)
        assertTrue(f.renameTo(t))
        t.setLastModified(System.currentTimeMillis() - 3 * 3600_000L)
        val r = Vault.openWithKeys(FileBlobStore(dir), v.keys)
        assertArrayEquals(data(9000, 1), r.content("D/kept.bin"))
        assertTrue(working(dir).isEmpty())
        assertEquals(1, stored(dir).size)
    }

    // ------------------------------------------------------------ the inbox

    private fun put(dir: File, rel: String, bytes: ByteArray, old: Boolean = true): File =
        File(dir, rel).apply { parentFile.mkdirs(); writeBytes(bytes); if (old) setLastModified(1_600_000_000_000) }

    @Test fun inbox_hidesWhatWasPutInTheFolder_keepingItsFolders() {
        val dir = tmp.newFolder("v")
        val v = Vault.create(FileBlobStore(dir), code)
        v.importStream("Trip", "already.jpg", ByteArrayInputStream(data(10)), 10, 1)
        put(dir, "Trip/beach.jpg", data(50_000, 1))
        put(dir, "Trip/Day 2/night.mp4", data(H + T + 5, 2))
        put(dir, "loose.pdf", data(7000, 3))
        put(dir, "Trip/Day 2/.hidden-note", data(5, 4))
        File(dir, "Empty one").mkdirs()
        val r = v.takeInbox("", System.currentTimeMillis())
        assertEquals(4, r.files)
        assertEquals(0, r.copied)
        assertTrue(r.failed.toString(), r.failed.isEmpty())
        assertArrayEquals(data(50_000, 1), v.content("Trip/beach.jpg"))
        assertArrayEquals(data(H + T + 5, 2), v.content("Trip/Day 2/night.mp4"))
        assertArrayEquals(data(7000, 3), v.content("loose.pdf"))
        assertArrayEquals(data(10), v.content("Trip/already.jpg"))
        assertTrue(v.isDir("Empty one"))
        assertNull("the folder was filled, not doubled", v.entry("Trip (2)"))
        assertEquals("only the vault's own files are left", setOf(".nomedia", ".vk", ".data"), dir.list()!!.toSet())
        assertTrue(working(dir).isEmpty())
        val again = Vault.openWithCode(FileBlobStore(dir), code)
        assertArrayEquals(data(H + T + 5, 2), again.content("Trip/Day 2/night.mp4"))
        assertTrue(again.isDir("Empty one"))
    }

    @Test fun inbox_waitsForWhatIsStillBeingCopiedIn() {
        val dir = tmp.newFolder("v")
        val v = Vault.create(FileBlobStore(dir), code)
        put(dir, "Done/a.bin", data(100, 1))
        put(dir, "Copying/b.bin", data(100, 2), old = false)
        put(dir, "Copying/c.bin", data(100, 3))
        val r = v.takeInbox("", System.currentTimeMillis() - 60_000)
        assertEquals(1, r.files)
        assertEquals(1, r.waiting)
        assertTrue(File(dir, "Copying/b.bin").isFile && File(dir, "Copying/c.bin").isFile)
        assertNull(v.entry("Copying"))
        assertArrayEquals(data(100, 1), v.content("Done/a.bin"))
    }

    @Test fun storedFilesOf103_inTheFolder_areNotTakenAsInbox() {
        val dir = tmp.newFolder("v")
        val v = Vault.create(FileBlobStore(dir), code)
        val name = Rand.hex(10)
        put(dir, name, "TJVBLOB1".toByteArray() + data(10)) // a 1.0.3 stored file (it starts with the header): not Tj's
        assertTrue(v.store.inbox().isEmpty())
    }

    // ------------------------------------------------------------ files of 1.0.4 (v2)

    @Test fun filesFrom104_stillOpen_andAreReStoredLight() {
        val dir = tmp.newFolder("v")
        val v = Vault.create(FileBlobStore(dir), code)
        val kf = KeyFile.parse(File(dir, KeyFile.NAME).readBytes())
        val movie = data(H + T + 3000, 9)
        val iv = Rand.bytes(16)
        val h = BlobHeader(false, kf.salt, iv, "Old/film.mp4", 1_600_000_000_000, full = true).bytes(v.keys.enc)
        val content = movie.copyOf().also { Scrambler(v.keys.enc, iv, it.size.toLong(), full = true).apply(0, it, 0, it.size) }
        File(File(dir, BlobStore.DATA_DIR), Rand.hex(10)).writeBytes(h + content)
        val r = Vault.openWithKeys(FileBlobStore(dir), v.keys)
        assertEquals(2, r.entry("Old/film.mp4")!!.fmt)
        assertArrayEquals(movie, r.content("Old/film.mp4"))
        assertEquals(Vault.Upkeep.DID_ONE, r.upgradeOne())
        assertEquals(Vault.Upkeep.NOTHING_LEFT, r.upgradeOne())
        assertEquals(3, r.entry("Old/film.mp4")!!.fmt)
        assertArrayEquals(movie, Vault.openWithCode(FileBlobStore(dir), code).content("Old/film.mp4"))
        assertEquals(1, stored(dir).size)
    }
}
