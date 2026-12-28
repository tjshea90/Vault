package com.tjshea.vault.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import kotlin.random.Random

/** Encrypted folders (1.3.0): what they do, that nothing of them shows while they are locked, and that everything else stays as it was. */
class BoxTest {
    @get:Rule val tmp = TemporaryFolder()
    @Before fun quick() { Kdf.quickForTests = true }

    private val code = RecoveryCode.generate()
    private val pw = "horse battery staple"
    private val pw2 = "a different one"
    private fun c(s: String) = s.toCharArray()
    private fun data(n: Int, seed: Int = n) = Random(seed).nextBytes(n)
    private fun Vault.add(dir: String, name: String, b: ByteArray) = importStream(dir, name, ByteArrayInputStream(b), b.size.toLong(), 1_650_000_000_000 + b.size)
    private fun Vault.content(path: String): ByteArray = ByteArrayOutputStream().also { exportTo(entry(path) ?: error("missing $path; there are ${paths()}"), it) }.toByteArray()
    private fun Vault.paths() = descendants("").map { it.path }.sorted()
    private fun stored(dir: File) = File(dir, BlobStore.DATA_DIR).listFiles()!!.filter { it.isFile && it.name != KeyFile.NOMEDIA }
    private fun raw(dir: File): Map<String, ByteArray> = stored(dir).associate { it.name to it.readBytes() }
    private fun again(dir: File, v: Vault, cache: ByteArray? = null) = Vault.openWithKeys(FileBlobStore(dir), v.keys, cache)
    private fun fails(what: String, f: () -> Unit): String {
        try { f() } catch (e: IOException) { return e.message ?: "" }
        fail("$what should have been refused"); return ""
    }

    /** A vault with normal files of every kind, and where they are stored. */
    private fun normalVault(dir: File): Vault {
        val v = Vault.create(FileBlobStore(dir), code)
        v.add("", "top secret plan.txt", data(500))
        v.mkdir("", "Docs"); v.mkdir("Docs", "Tax 2025"); v.mkdir("Docs", "Nothing in here")
        v.add("Docs/Tax 2025", "W-2 form.pdf", data(70_000))
        v.add("Docs/Tax 2025", "empty.txt", ByteArray(0))
        v.add("Docs", "letter to bank.docx", data(3_000))
        v.add("Movies", "holiday clip.mp4", data(BlobFooter.HEAD + BlobFooter.TAIL + 54_321))
        return v
    }
    private val inDocs = mapOf("Docs/Tax 2025/W-2 form.pdf" to 70_000, "Docs/Tax 2025/empty.txt" to 0, "Docs/letter to bank.docx" to 3_000)

    private fun encrypted(dir: File): Vault = normalVault(dir).also { v ->
        val b = v.boxes.convert("Docs", c(pw), c(pw))
        assertEquals(3, v.boxes.unfinished(b))
        val r = v.boxes.encryptRest(b)
        assertTrue("${r.failed}", r.finished); assertEquals(3, r.done)
        assertTrue(v.boxes.ready(b))
    }

    // ------------------------------------------------------------ the everyday way

    @Test fun encrypt_lock_open_read() {
        val dir = tmp.newFolder()
        val v = encrypted(dir)
        val before = v.paths()
        for ((p, n) in inDocs) assertArrayEquals(p, data(n), v.content(p))
        val b = v.boxes.at("Docs")!!
        v.boxes.close(b)
        assertEquals(listOf("Docs", "Movies", "Movies/holiday clip.mp4", "top secret plan.txt"), v.paths())
        assertTrue(v.entry("Docs")!!.isBox)
        assertNull(v.entry("Docs/letter to bank.docx"))
        assertEquals(0, v.children("Docs").size)
        assertFalse(v.boxes.open(b, c("horse battery stapla")))
        assertFalse(b.isOpen)
        assertTrue(v.boxes.open(b, c(pw)))
        assertEquals(before, v.paths())
        for ((p, n) in inDocs) assertArrayEquals(p, data(n), v.content(p))
        // The vault opened anew: locked, whatever it was before.
        val w = again(dir, v)
        assertEquals(listOf("Docs", "Movies", "Movies/holiday clip.mp4", "top secret plan.txt"), w.paths())
        assertEquals(0, w.unreadable); assertEquals(0, w.boxes.orphans)
        assertTrue(w.boxes.open(w.boxes.at("Docs")!!, c(pw)))
        assertEquals(before, w.paths())
        for ((p, n) in inDocs) assertArrayEquals(p, data(n), w.content(p))
        assertEquals(v.entry("Docs/letter to bank.docx")!!.modified, w.entry("Docs/letter to bank.docx")!!.modified)
        assertTrue(w.entry("Docs/Nothing in here")!!.isDir)
    }

    @Test fun twoFolders_eachWithItsOwnPassword_orTheSame() {
        val dir = tmp.newFolder()
        val v = normalVault(dir)
        val a = v.boxes.create("", "One", c(pw), c(pw)); val b = v.boxes.create("Movies", "Two", c(pw2), c(pw2)); val same = v.boxes.create("", "Three", c(pw), c(pw))
        v.add("One", "1.txt", data(1)); v.add("Movies/Two", "2.txt", data(2)); v.add("Three", "3.txt", data(3))
        val w = again(dir, v)
        val (wa, wb, ws) = listOf(a, b, same).map { x -> w.boxes.list().single { it.id == x.id } }
        assertFalse(w.boxes.open(wa, c(pw2))); assertFalse(w.boxes.open(wb, c(pw)))
        assertTrue(w.boxes.open(wa, c(pw))); assertTrue(w.boxes.open(wb, c(pw2)))
        assertArrayEquals(data(1), w.content("One/1.txt")); assertArrayEquals(data(2), w.content("Movies/Two/2.txt"))
        assertNull(w.entry("Three/3.txt")); assertFalse(ws.isOpen)
        w.boxes.close(wa)
        assertNull(w.entry("One/1.txt")); assertArrayEquals(data(2), w.content("Movies/Two/2.txt"))
        assertTrue(w.boxes.open(ws, c(pw))); assertArrayEquals(data(3), w.content("Three/3.txt"))
        assertFalse("each has a key of its own", w.boxes.list().map { bytesToHex(it.record.wrapped) }.toSet().size < 3)
    }

    @Test fun newPassword_isTypedTwice_andFollowsTheRules() {
        val v = normalVault(tmp.newFolder())
        val n = stored(File((v.store as FileBlobStore).dir.path)).size
        assertTrue(fails("two different ones") { v.boxes.convert("Docs", c(pw), c("$pw ")) }.contains("not the same"))
        for (bad in listOf("", "1234567", "123456789", " with a space first")) fails(bad) { v.boxes.create("", "X", c(bad), c(bad)) }
        assertEquals("nothing is left behind", n, stored(v.store.dir).size)
        assertTrue(v.boxes.list().isEmpty())
        assertArrayEquals(data(3_000), v.content("Docs/letter to bank.docx"))
        assertNull(v.entry("X"))
        assertNotNull(v.boxes.create("", "X", c(pw), c(pw)))
    }

    @Test fun changePassword() {
        val dir = tmp.newFolder()
        val v = encrypted(dir)
        val b = v.boxes.at("Docs")!!
        val before = raw(dir)
        assertFalse(v.boxes.changePassword(b, c(pw2), c("something new"), c("something new")))
        assertTrue(fails("two different ones") { v.boxes.changePassword(b, c(pw), c("something new"), c("something neu")) }.contains("not the same"))
        assertTrue(v.boxes.changePassword(b, c(pw), c("something new"), c("something new")))
        // The files were not touched; the three old copies of the record are gone.
        val after = raw(dir)
        for ((n, x) in before) if (x.size != BoxRecord.SIZE || !BoxRecord.looksLike(x)) assertArrayEquals(x, after[n]) else assertNull("an old record is still there", after[n])
        val w = again(dir, v); val wb = w.boxes.at("Docs")!!
        assertFalse(w.boxes.open(wb, c(pw)))
        assertTrue(w.boxes.open(wb, c("something new")))
        for ((p, n) in inDocs) assertArrayEquals(p, data(n), w.content(p))
        // Also while the folder is locked.
        w.boxes.close(wb)
        assertTrue(w.boxes.changePassword(wb, c("something new"), c(pw2), c(pw2)))
        assertFalse(wb.isOpen)
        assertTrue(w.boxes.open(wb, c(pw2)))
    }

    @Test fun turnOff_makesItANormalFolderAgain() {
        val dir = tmp.newFolder()
        val v = encrypted(dir)
        val before = v.paths()
        val r = v.boxes.turnOff(v.boxes.at("Docs")!!)
        assertTrue("${r.failed}", r.finished)
        assertTrue(v.boxes.list().isEmpty())
        for (x in listOf(v, again(dir, v))) {
            assertEquals(before, x.paths())
            assertTrue(x.descendants("").none { it.box != null })
            assertTrue(x.descendants("").all { it.isDir || it.fmt == 3 })
            for ((p, n) in inDocs) assertArrayEquals(p, data(n), x.content(p))
            assertEquals(1_650_000_003_000, x.entry("Docs/letter to bank.docx")!!.modified)
        }
        // Of the encrypted files none is left (only the retired record).
        assertTrue(raw(dir).values.none { BoxFile.looksLike(it) })
        assertNotNull(again(dir, v).boxes.create("", "Docs 2", c(pw), c(pw)))
    }

    @Test fun filesInside_canBeRenamedMovedCopiedDeleted() {
        val dir = tmp.newFolder()
        val v = encrypted(dir)
        assertEquals("Docs/Tax old", v.rename("Docs/Tax 2025", "Tax old"))
        v.mkdir("Docs", "Sub"); v.move(listOf("Docs/letter to bank.docx"), "Docs/Sub")
        v.copy(listOf("Docs/Sub"), "Docs/Tax old")
        v.add("Docs/Sub", "letter to bank.docx", data(9))
        v.delete(listOf("Docs/Tax old/empty.txt", "Docs/Nothing in here"))
        val want = listOf("Docs", "Docs/Sub", "Docs/Sub/letter to bank (2).docx", "Docs/Sub/letter to bank.docx", "Docs/Tax old", "Docs/Tax old/Sub", "Docs/Tax old/Sub/letter to bank.docx", "Docs/Tax old/W-2 form.pdf")
        for (x in listOf(v, again(dir, v).also { assertTrue(it.boxes.open(it.boxes.at("Docs")!!, c(pw))) })) {
            assertEquals(want, x.paths().filter { isInside(it, "Docs") })
            assertArrayEquals(data(3_000), x.content("Docs/Sub/letter to bank.docx")); assertArrayEquals(data(9), x.content("Docs/Sub/letter to bank (2).docx"))
            assertArrayEquals(data(3_000), x.content("Docs/Tax old/Sub/letter to bank.docx")); assertArrayEquals(data(70_000), x.content("Docs/Tax old/W-2 form.pdf"))
            assertEquals(0, x.boxes.list().single().unreadable)
        }
    }

    @Test fun overTheBorder_filesAreStoredAnew() {
        val dir = tmp.newFolder()
        val v = encrypted(dir)
        assertTrue(v.crossesBox(listOf("Docs/letter to bank.docx"), "")); assertTrue(v.crossesBox(listOf("Movies"), "Docs"))
        assertFalse(v.crossesBox(listOf("Docs/letter to bank.docx"), "Docs/Tax 2025")); assertFalse(v.crossesBox(listOf("Docs"), "Movies")); assertFalse(v.crossesBox(listOf("Movies"), ""))
        v.move(listOf("Movies"), "Docs")
        v.move(listOf("Docs/Tax 2025"), "")
        v.copy(listOf("top secret plan.txt"), "Docs"); v.copy(listOf("Docs/letter to bank.docx"), "")
        for (x in listOf(v, again(dir, v).also { assertTrue(it.boxes.open(it.boxes.at("Docs")!!, c(pw))) })) {
            assertEquals(
                listOf("Docs", "Docs/Movies", "Docs/Movies/holiday clip.mp4", "Docs/Nothing in here", "Docs/letter to bank.docx", "Docs/top secret plan.txt", "Tax 2025", "Tax 2025/W-2 form.pdf", "Tax 2025/empty.txt", "letter to bank.docx", "top secret plan.txt"),
                x.paths(),
            )
            for (e in x.descendants("")) if (!e.isDir) assertEquals(e.path, if (isInside(e.path, "Docs")) 4 else 3, e.fmt)
            assertArrayEquals(data(BlobFooter.HEAD + BlobFooter.TAIL + 54_321), x.content("Docs/Movies/holiday clip.mp4"))
            assertArrayEquals(data(70_000), x.content("Tax 2025/W-2 form.pdf")); assertArrayEquals(data(3_000), x.content("letter to bank.docx"))
        }
        assertEquals(0, stored(dir).count { it.name.startsWith(".") })
    }

    @Test fun theFolderItself_movesByItsRecordAlone_lockedToo() {
        val dir = tmp.newFolder()
        val v = encrypted(dir)
        val b = v.boxes.at("Docs")!!
        v.boxes.close(b)
        val files = raw(dir).filterValues { !BoxRecord.looksLike(it) }
        v.rename("Docs", "Papers"); v.move(listOf("Papers"), "Movies"); v.rename("Movies", "Films")
        assertEquals("Films/Papers", b.path)
        for ((n, x) in raw(dir).filterValues { !BoxRecord.looksLike(it) }) if (files.containsKey(n) && BoxFile.looksLike(x)) assertArrayEquals(files[n], x)
        assertTrue(v.boxes.open(b, c(pw)))
        assertArrayEquals(data(3_000), v.content("Films/Papers/letter to bank.docx"))
        v.rename("Films", "Movies")
        assertArrayEquals(data(3_000), v.content("Movies/Papers/letter to bank.docx"))
        val w = again(dir, v)
        assertTrue(w.boxes.open(w.boxes.at("Movies/Papers")!!, c(pw)))
        assertArrayEquals(data(70_000), w.content("Movies/Papers/Tax 2025/W-2 form.pdf"))
    }

    // ------------------------------------------------------------ what is refused

    @Test fun refused() {
        val dir = tmp.newFolder()
        val v = encrypted(dir)
        v.boxes.create("", "Other", c(pw2), c(pw2))
        val b = v.boxes.at("Docs")!!
        fails("the whole vault") { v.boxes.convert("", c(pw), c(pw)) }
        fails("one in another") { v.boxes.convert("Docs/Tax 2025", c(pw), c(pw)) }
        fails("one in another") { v.boxes.create("Docs", "In", c(pw), c(pw)) }
        fails("one moved into another") { v.move(listOf("Other"), "Docs") }
        fails("one copied as a whole") { v.copy(listOf("Other"), "") }
        v.mkdir("", "Holder"); v.move(listOf("Other"), "Holder")
        fails("a folder that holds one, encrypted") { v.boxes.convert("Holder", c(pw), c(pw)) }
        fails("a folder that holds one, moved in") { v.move(listOf("Holder"), "Docs") }
        fails("saved over by another app") { v.overwrite("Docs/letter to bank.docx", ByteArrayInputStream(ByteArray(3)), 3, 0) }
        assertNull(v.adopt("Docs", "x", 0, 5) { fail("nothing may be renamed into an encrypted folder"); true })
        // Deleting needs a word of its own, and without it nothing at all goes.
        val before = v.paths()
        try { v.delete(listOf("top secret plan.txt", "Holder")); fail() } catch (e: HoldsBoxException) { assertTrue(e.message!!.contains("Other")) }
        try { v.delete(listOf("Docs")); fail() } catch (_: HoldsBoxException) {}
        assertEquals(before, v.paths())
        // Locked: nothing goes in or out.
        v.boxes.close(b)
        fails("into a locked one") { v.add("Docs", "new.txt", data(4)) }
        fails("into a locked one") { v.mkdir("Docs", "new") }
        fails("moved into a locked one") { v.move(listOf("top secret plan.txt"), "Docs") }
        fails("copied into a locked one") { v.copy(listOf("top secret plan.txt"), "Docs") }
        assertEquals(1, v.descendants("").count { it.path == "top secret plan.txt" })
        assertTrue(v.boxes.open(b, c(pw)))
        assertEquals(before, v.paths())
    }

    @Test fun deletedWithEverythingInIt_openOrLocked() {
        for (locked in listOf(false, true)) {
            val dir = tmp.newFolder()
            val v = encrypted(dir)
            v.move(listOf("Docs"), "Movies")
            if (locked) v.boxes.close(v.boxes.list().single())
            v.delete(listOf("Movies"), withBoxes = true)
            assertEquals(listOf("top secret plan.txt"), v.paths())
            assertTrue(raw(dir).values.none { BoxFile.looksLike(it) })
            val w = again(dir, v)
            assertEquals(listOf("top secret plan.txt"), w.paths()); assertEquals(0, w.unreadable); assertTrue(w.boxes.list().isEmpty())
        }
    }

    @Test fun emptied_theFolderCanGo_andOnlyThen() {
        val dir = tmp.newFolder()
        val v = encrypted(dir)
        val b = v.boxes.at("Docs")!!
        assertFalse(v.boxes.removeIfEmpty(b))
        v.move(v.children("Docs").map { it.path }, "Movies")
        assertTrue(v.boxes.removeIfEmpty(b))
        assertNull(v.entry("Docs")); assertArrayEquals(data(70_000), again(dir, v).content("Movies/Tax 2025/W-2 form.pdf"))
    }

    // ------------------------------------------------------------ locked in the middle of work

    @Test fun lockedWhileWriting_theWorkEnds_andNothingIsLost() {
        val dir = tmp.newFolder()
        val v = encrypted(dir)
        val b = v.boxes.at("Docs")!!
        val big = data(900_000)
        class Locking(val at: Int) : InputStream() {
            var pos = 0
            override fun read(): Int = throw UnsupportedOperationException()
            override fun read(x: ByteArray, off: Int, len: Int): Int {
                if (pos >= big.size) return -1
                if (pos >= at && b.isOpen) v.boxes.close(b)
                val n = minOf(len, big.size - pos, 100_000); System.arraycopy(big, pos, x, off, n); pos += n; return n
            }
        }
        for (at in listOf(0, 400_000, 800_000)) {
            try { v.importStream("Docs", "big.bin", Locking(at), big.size.toLong(), 0); fail() } catch (_: CancelledException) {}
            assertFalse(b.isOpen); assertEquals(0, stored(dir).count { it.name.startsWith(BlobStore.TEMP_PREFIX) })
            assertTrue(v.boxes.open(b, c(pw)))
            assertNull(v.entry("Docs/big.bin"))
        }
        // While a normal folder is being encrypted: what is done stays done, the rest stays as it was.
        val m = v.boxes.convert("Movies", c(pw2), c(pw2))
        val r = v.boxes.encryptRest(m, BoxWork(progress = { v.boxes.close(m) }))
        assertTrue(r.cancelled); assertFalse(r.finished)
        assertEquals(1, v.boxes.unfinished(m))
        assertNull("nothing under a locked folder may be listed", v.entry("Movies/holiday clip.mp4"))
        assertTrue(v.boxes.open(m, c(pw2)))
        assertArrayEquals(data(BlobFooter.HEAD + BlobFooter.TAIL + 54_321), v.content("Movies/holiday clip.mp4"))
        assertTrue(v.boxes.encryptRest(m).finished)
        assertArrayEquals(data(BlobFooter.HEAD + BlobFooter.TAIL + 54_321), v.content("Movies/holiday clip.mp4"))
    }

    @Test fun lockedWhileReading_noMoreComesOut() {
        val v = encrypted(tmp.newFolder())
        val b = v.boxes.at("Docs")!!
        val r = v.reader(v.entry("Docs/Tax 2025/W-2 form.pdf")!!)
        val buf = ByteArray(1000)
        assertEquals(1000, r.read(0, buf, 0, 1000))
        v.boxes.close(b)
        try { r.read(1000, buf, 0, 1000); fail() } catch (_: BoxLockedException) {}
        assertTrue(v.boxes.open(b, c(pw)))
        try { r.read(1000, buf, 0, 1000); fail("a reader from before the lock") } catch (_: BoxLockedException) {}
        r.close()
        assertArrayEquals(data(70_000), v.content("Docs/Tax 2025/W-2 form.pdf"))
    }

    @Test fun vaultLocked_noFolderOpensAgain() {
        val v = encrypted(tmp.newFolder())
        val b = v.boxes.at("Docs")!!
        v.boxes.closeAll()
        assertFalse(b.isOpen)
        assertTrue(v.paths().none { it.startsWith("Docs/") })
        try { v.boxes.open(b, c(pw)); fail() } catch (_: CancelledException) {}
        assertFalse(b.isOpen)
        try { v.boxes.create("", "Late", c(pw), c(pw)); fail() } catch (_: CancelledException) {}
    }

    /** Files put under a folder of the same path while it is locked (a copy that began before it was encrypted). */
    @Test fun normalFileUnderALockedFolder_doesNotShow_andWaits() {
        val dir = tmp.newFolder()
        val v = normalVault(dir)
        val x = data(5_000, 1)
        val slow = object : InputStream() {
            var step = 0
            override fun read() = throw UnsupportedOperationException()
            override fun read(b: ByteArray, off: Int, len: Int): Int = when (step++) {
                0 -> { val k = v.boxes.convert("Docs", c(pw), c(pw)); assertTrue(v.boxes.encryptRest(k).finished); v.boxes.close(k); System.arraycopy(x, 0, b, off, x.size); x.size }
                else -> -1
            }
        }
        v.importStream("Docs", "late.bin", slow, x.size.toLong(), 0)
        assertNull(v.entry("Docs/late.bin"))
        val b = v.boxes.at("Docs")!!
        assertEquals(1, v.boxes.unfinished(b))
        assertTrue(v.boxes.open(b, c(pw)))
        assertArrayEquals(x, v.content("Docs/late.bin"))
        assertFalse(v.boxes.ready(b)); assertTrue(v.boxes.encryptRest(b).finished)
        assertEquals(4, v.entry("Docs/late.bin")!!.fmt); assertArrayEquals(x, v.content("Docs/late.bin"))
    }

    // ------------------------------------------------------------ nothing of it shows

    private fun assertNowhere(what: String, haystack: ByteArray, needles: List<ByteArray>, where: String) {
        val text = String(haystack, Charsets.ISO_8859_1)
        for (n in needles) if (text.contains(String(n, Charsets.ISO_8859_1))) fail("$what found in $where")
    }

    @Test fun nothingOfALockedFolder_isInTheStorage_norForWhoHasTheVaultsKey() {
        val dir = tmp.newFolder()
        val v = encrypted(dir)
        val b = v.boxes.at("Docs")!!
        v.rename("Docs/letter to bank.docx", "letter to lawyer.docx")
        val names = listOf("W-2 form", "letter to bank", "letter to lawyer", "Tax 2025", "Nothing in here", "empty.txt", pw).flatMap { listOf(it.toByteArray(), it.toByteArray(Charsets.UTF_16LE)) }
        val parts = listOf(data(70_000), data(3_000)).flatMap { x -> listOf(0, 500, x.size - 24).map { x.copyOfRange(it, it + 24) } }
        for (f in dir.walk().filter { it.isFile }) assertNowhere("a name or content", f.readBytes(), names + parts, f.name)
        // With the vault's own key: the list of names, every sealed name, every record. Only the folder's own name is there.
        for (open in listOf(true, false)) {
            if (!open) v.boxes.close(b)
            assertNowhere("a name", Gcm.openPacked(v.keys.enc, v.cacheBytes()), names, "the list of names, folder open: $open")
        }
        for (x in raw(dir).values) {
            if (BoxFile.looksLike(x)) {
                assertTrue(runCatching { BlobHeader.parse(x.copyOf(BlobHeader.SIZE), v.keys.enc) }.isFailure)
                assertTrue(runCatching { BlobFooter.parse(x.copyOfRange(x.size - BlobFooter.SIZE, x.size), v.keys.enc) }.isFailure)
                assertArrayEquals(b.record.id, BoxFile.route(x, 0, BoxFile.routeKey(v.keys.enc), x.copyOfRange(12, 28)))
            }
            if (BoxRecord.looksLike(x)) { val r = BoxRecord.parse(x, v.keys.enc, x.copyOfRange(12, 28)); assertEquals("Docs", r.path); assertNull(r.unlock(v.keys.enc)) }
        }
        // Search finds nothing in it while it is locked, and everything while it is open.
        assertTrue(v.search("letter").isEmpty()); assertTrue(v.search("w-2").isEmpty())
        assertTrue(v.boxes.open(b, c(pw)))
        assertEquals(1, v.search("letter").size)
        assertEquals("other apps are told the number of normal ones", 2, v.count())
    }

    @Test fun theListOfNames_isUsedForThem_andStillRight() {
        val dir = tmp.newFolder()
        val v = encrypted(dir)
        again(dir, v).let { w ->
            val cache = w.cacheBytes()
            val reads = Counting(FileBlobStore(dir))
            val x = Vault.openWithKeys(reads, v.keys, cache)
            assertEquals(1, x.boxes.list().size); assertEquals(w.paths(), x.paths())
            assertTrue("a file whose place is known is not read again: ${reads.opened}", reads.opened <= 12)
            assertTrue(x.boxes.open(x.boxes.at("Docs")!!, c(pw))); for ((p, n) in inDocs) assertArrayEquals(data(n), x.content(p))
        }
    }
    private class Counting(val s: BlobStore) : BlobStore by s {
        var opened = 0
        override fun openRead(name: String): RandomFile { opened++; return s.openRead(name) }
    }

    // ------------------------------------------------------------ everything else stays as it was

    @Test fun filesOutside_areNotTouched_byAnythingDoneWithEncryptedFolders() {
        val dir = tmp.newFolder()
        val v = normalVault(dir)
        val inside = v.descendants("Docs").mapNotNull { it.blob }.toSet() + v.entry("Docs")!!.blob
        fun outside() = raw(dir).filterKeys { it in keep }.mapValues { (n, b) -> b.contentHashCode() to File(File(dir, BlobStore.DATA_DIR), n).lastModified() }
        keep = raw(dir).keys - inside.filterNotNull().toSet()
        assertEquals(2, keep.size)
        val before = outside()
        val b = v.boxes.convert("Docs", c(pw), c(pw)); v.boxes.encryptRest(b)
        v.add("Docs", "more.bin", data(100_000)); v.rename("Docs/more.bin", "less.bin"); v.delete(listOf("Docs/less.bin"))
        v.boxes.changePassword(b, c(pw), c(pw2), c(pw2)); v.rename("Docs", "Papers"); v.boxes.close(b); v.boxes.open(b, c(pw2))
        while (v.upgradeOne() == Vault.Upkeep.DID_ONE) Unit
        v.boxes.turnOff(b)
        v.boxes.convert("Papers", c(pw), c(pw)).let { v.boxes.encryptRest(it) }
        val w = again(dir, v)
        while (w.upgradeOne() == Vault.Upkeep.DID_ONE) Unit
        w.delete(listOf("Papers"), withBoxes = true)
        assertEquals(before, outside())
        assertArrayEquals(File(dir, KeyFile.NAME).readBytes(), File(dir, KeyFile.NAME).readBytes())
    }
    private var keep: Set<String> = emptySet()

    /** Vault re-stores old files (1.0.3, 1.0.4) in today's normal format by itself: never one of an encrypted folder. */
    @Test fun upkeep_leavesEncryptedFilesAlone() {
        val dir = tmp.newFolder()
        val v = encrypted(dir)
        assertTrue(v.olderFormat().isEmpty())
        val before = raw(dir).mapValues { it.value.contentHashCode() }
        assertEquals(Vault.Upkeep.NOTHING_LEFT, v.upgradeOne())
        assertEquals(before, raw(dir).mapValues { it.value.contentHashCode() })
    }

    @Test fun whatTjPutsInTheVaultFolder_neverGoesIntoAnEncryptedFolder() {
        val dir = tmp.newFolder()
        val v = encrypted(dir)
        for (locked in listOf(false, true)) {
            if (locked) v.boxes.close(v.boxes.at("Docs")!!)
            File(dir, "Docs").mkdirs(); File(dir, "Docs/from outside $locked.txt").writeBytes(data(40)); File(dir, "Docs").walk().forEach { it.setLastModified(1_600_000_000_000) }
            val r = v.takeInbox("", System.currentTimeMillis())
            assertTrue("${r.failed}", r.failed.isEmpty())
            val e = v.descendants("").single { it.name == "from outside $locked.txt" }
            assertNull(e.box); assertTrue(e.path, e.path.startsWith("Docs (")); assertArrayEquals(data(40), v.content(e.path))
        }
    }

    // ------------------------------------------------------------ damage and loss

    @Test fun keyFileLost_onlyEncryptedFilesInTheVault_itStillOpens() {
        val dir = tmp.newFolder()
        val v = Vault.create(FileBlobStore(dir), code)
        v.boxes.create("", "Only", c(pw), c(pw)); v.add("Only", "a.bin", data(5))
        assertTrue(File(dir, KeyFile.NAME).delete())
        try { Vault.openWithCode(FileBlobStore(dir), RecoveryCode.generate()); fail() } catch (_: WrongCodeException) {}
        val w = Vault.openWithCode(FileBlobStore(dir), code)
        assertTrue(w.boxes.open(w.boxes.at("Only")!!, c(pw))); assertArrayEquals(data(5), w.content("Only/a.bin"))
        // A wrong key file put in its place.
        File(dir, KeyFile.NAME).writeBytes(ByteArray(80) { 1 })
        assertTrue(Vault.openWithKeys(FileBlobStore(dir), v.keys).boxes.at("Only") != null)
    }

    @Test fun twoOfThreeRecordsLost_nothingHappens_andTheyAreMadeAgain() {
        val dir = tmp.newFolder()
        val v = encrypted(dir)
        val records = { raw(dir).filterValues { BoxRecord.looksLike(it) }.keys }
        assertEquals(3, records().size)
        records().take(2).forEach { File(dir, "${BlobStore.DATA_DIR}/$it").delete() }
        val w = again(dir, v)
        assertEquals(3, records().size)
        assertTrue(w.boxes.open(w.boxes.at("Docs")!!, c(pw))); for ((p, n) in inDocs) assertArrayEquals(data(n), w.content(p))
    }

    @Test fun allRecordsLost_theFilesAreSaidToBeThere_andKept() {
        val dir = tmp.newFolder()
        val v = encrypted(dir)
        val kept = raw(dir).filterValues { BoxRecord.looksLike(it) }
        kept.keys.forEach { File(dir, "${BlobStore.DATA_DIR}/$it").delete() }
        val w = again(dir, v)
        assertTrue(w.boxes.list().isEmpty()); assertEquals(5, w.boxes.orphans); assertEquals(0, w.unreadable)
        // One copy put back (from a backup): everything is there again.
        kept.entries.first().let { File(dir, "${BlobStore.DATA_DIR}/${it.key}").writeBytes(it.value) }
        val x = again(dir, v, w.cacheBytes())
        assertEquals(0, x.boxes.orphans); assertTrue(x.boxes.open(x.boxes.at("Docs")!!, c(pw))); for ((p, n) in inDocs) assertArrayEquals(data(n), x.content(p))
    }

    @Test fun damagedFile_isAnError_andTheOthersOpen() {
        val dir = tmp.newFolder()
        val v = encrypted(dir)
        val e = v.entry("Docs/Tax 2025/W-2 form.pdf")!!
        val f = File(dir, "${BlobStore.DATA_DIR}/${e.blob}")
        val good = f.readBytes()
        f.writeBytes(good.copyOf().also { it[good.size - 5000] = (it[good.size - 5000] + 1).toByte() })
        assertTrue(runCatching { v.content(e.path) }.exceptionOrNull() is DamagedException)
        assertArrayEquals("its first part is whole", data(70_000).copyOf(1000), v.reader(e).use { r -> ByteArray(1000).also { r.read(0, it, 0, 1000) } })
        // Encrypting is turned off: this one stays encrypted and is named, the rest is done, and the folder stays one.
        val r = v.boxes.turnOff(v.boxes.at("Docs")!!)
        assertFalse(r.finished); assertEquals(1, r.failed.size); assertTrue(r.failed[0].startsWith("W-2 form.pdf"))
        assertArrayEquals(data(3_000), v.content("Docs/letter to bank.docx"))
        f.writeBytes(good)
        val w = again(dir, v); val b = w.boxes.at("Docs")!!
        assertTrue(b.turningOff); assertTrue(w.boxes.open(b, c(pw)))
        assertArrayEquals(data(70_000), w.content(e.path))
        assertTrue(w.boxes.turnOff(b).finished)
        for ((p, n) in inDocs) assertArrayEquals(data(n), w.content(p))
    }

    @Test fun nameLost_theContentIsStillThere() {
        val dir = tmp.newFolder()
        val v = encrypted(dir)
        val blob = v.entry("Docs/letter to bank.docx")!!.blob!!
        val f = File(dir, "${BlobStore.DATA_DIR}/$blob")
        val good = f.readBytes()
        for (what in listOf("the first block", "the name only")) {
            val x = good.copyOf()
            if (what == "the first block") ByteArray(4096).copyInto(x) else x[100] = (x[100] + 1).toByte()
            f.writeBytes(x)
            val w = again(dir, v)
            assertTrue(what, w.boxes.open(w.boxes.at("Docs")!!, c(pw)))
            val e = w.descendants("Docs").single { it.blob == blob }
            assertTrue(e.path, e.path.contains(Vault.RECOVERED)); assertArrayEquals(what, data(3_000), w.content(e.path))
            assertEquals(0, w.unreadable)
        }
    }

    /** Someone puts an old copy of a file back, or another file's bytes under its name: never wrong content, never a crash. */
    @Test fun swappedFiles_areFoundUnderTheirOwnNames() {
        val dir = tmp.newFolder()
        val v = encrypted(dir)
        val a = File(dir, "${BlobStore.DATA_DIR}/${v.entry("Docs/letter to bank.docx")!!.blob}"); val b = File(dir, "${BlobStore.DATA_DIR}/${v.entry("Docs/Tax 2025/W-2 form.pdf")!!.blob}")
        val x = a.readBytes(); a.writeBytes(b.readBytes()); b.writeBytes(x)
        val w = again(dir, v); assertTrue(w.boxes.open(w.boxes.at("Docs")!!, c(pw)))
        for ((p, n) in inDocs) assertArrayEquals(data(n), w.content(p))
    }

    // ------------------------------------------------------------ two of the same name

    @Test fun aNormalFolderOfTheSameName_doesNotDisturbIt() {
        val dir = tmp.newFolder()
        val v = encrypted(dir)
        // Another Vault object (an older one, opened before) puts a normal file under the folder's path.
        v.boxes.close(v.boxes.at("Docs")!!)
        val store = FileBlobStore(dir)
        val w = Vault.openWithKeys(store, v.keys)
        w.writeBlob("Docs/letter to bank.docx", ByteArrayInputStream(data(77)), 77, 5, {}, { false })
        val x = again(dir, v); val b = x.boxes.at("Docs")!!
        assertEquals(1, x.boxes.unfinished(b)); assertTrue(x.paths().none { it.startsWith("Docs/") })
        assertTrue(x.boxes.open(b, c(pw)))
        assertArrayEquals(data(3_000), x.content("Docs/letter to bank.docx")); assertArrayEquals(data(77), x.content("Docs/letter to bank (2).docx"))
        assertTrue(x.boxes.encryptRest(b).finished)
        assertArrayEquals(data(77), x.content("Docs/letter to bank (2).docx"))
    }

    @Test fun manyFiles_openQuickly() {
        val dir = tmp.newFolder()
        val v = Vault.create(FileBlobStore(dir), code)
        val b = v.boxes.create("", "Many", c(pw), c(pw))
        repeat(1500) { v.add("Many/Folder ${it % 20}", "file $it.txt", data(it % 50)) }
        v.boxes.close(b)
        val t = System.nanoTime(); assertTrue(v.boxes.open(b, c(pw))); val ms = (System.nanoTime() - t) / 1_000_000
        println("opening a folder with 1500 files: $ms ms")
        assertEquals(1500, v.descendants("Many").count { !it.isDir })
        assertTrue("$ms ms", ms < 3000)
    }
}
