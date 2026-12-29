package com.tjshea.vault.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.IOException
import java.util.concurrent.CountDownLatch
import kotlin.random.Random

/** What the two reviews of the finished encrypted folders found (2026-12-28), each as a test of how it should be. */
class BoxReviewTest : BoxCutBase() {
    private fun data(n: Int) = Random(n).nextBytes(n)
    private fun Vault.add(dir: String, name: String, b: ByteArray, into: Box? = null) = importStream(dir, name, ByteArrayInputStream(b), b.size.toLong(), 1_650_000_000_000 + b.size, into = into)
    private fun open(disk: MemDisk, unlock: Boolean = true): Pair<CutStore, Vault> { val s = CutStore(disk); return s to Vault.openWithKeys(s, keys).also { if (unlock) it.unlock() } }

    private class Hook(val s: BlobStore) : BlobStore by s {
        var onWrite: ((String) -> Unit)? = null
        var onName: ((String) -> Unit)? = null
        var keep: ((String) -> Boolean)? = null
        var free = -1L
        override fun openReadWrite(name: String): RandomFile { onWrite?.invoke(name); return s.openReadWrite(name) }
        override fun rename(from: String, to: String): Boolean = s.rename(from, to).also { if (it) onName?.invoke(to) }
        override fun delete(name: String): Boolean = if (keep?.invoke(name) == true) false else s.delete(name)
        override fun freeSpace() = free
    }

    // ------------------------------------------------------------ a folder above gets another name

    private class Renaming(val h: Hook, val v: Vault, val b: Box)

    private fun renaming(): Renaming {
        val h = Hook(CutStore(MemDisk()))
        val v = Vault.create(h, RecoveryCode.generate())
        v.mkdir("", "Old")
        for (i in 1..5) v.add("Old", "plain $i.txt", data(100 + i))
        val b = v.boxes.create("Old", "Private", p(PW), p(PW))
        v.add("Old/Private", "secret diary.txt", data(777))
        return Renaming(h, v, b)
    }

    /** Runs [f] once on another thread, when the box's record says the new place and the normal files are still being written. */
    private fun Renaming.during(f: () -> Unit) {
        var done = false
        h.onWrite = { name ->
            if (!done && b.record.path.startsWith("New/") && v.byPath.values.any { it.blob == name && it.box == null }) {
                done = true
                var err: Throwable? = null
                Thread { try { f() } catch (t: Throwable) { err = t } }.also { it.start(); it.join(10_000) }
                err?.let { throw it }
            }
        }
        v.rename("Old", "New")
        h.onWrite = null
        assertTrue("the moment came", done)
    }

    @Test fun whileAFolderAboveIsRenamed_nothingOfItIsSeenOutside() = with(renaming()) {
        during {
            assertEquals(emptyList<String>(), v.search("secret", 300, boxed = false).map { it.path })
            assertEquals(b, v.boxes.over("Old/Private/secret diary.txt"))
            v.boxes.close(b)
            assertEquals("locked in that moment", emptyList<String>(), v.search("secret").map { it.path })
        }
        assertEquals("New/Private", b.path)
        assertTrue(v.boxes.open(b, p(PW)))
        assertArrayEquals(data(777), v.bytes(v.entry("New/Private/secret diary.txt")!!))
    }

    @Test fun whatIsAddedInThatMoment_isEncrypted_andListed() = with(renaming()) {
        during { assertEquals(b, v.add("Old/Private", "new secret.txt", data(999), b).box); v.mkdir("Old/Private", "Sub", b) }
        assertEquals(listOf("Sub", "new secret.txt", "secret diary.txt"), v.children("New/Private").map { it.name }.sorted())
        assertTrue(v.children("New/Private").all { it.box === b })
        assertNull(v.entry("Old"))
    }

    /** The moment itself: the file is on the disk already when the folder gets its new place, and is put in the list after. */
    @Test fun finishedWhileTheFolderMoves_itIsListedAtTheNewPlace() = with(renaming()) {
        val sealed = CountDownLatch(1); val renamed = CountDownLatch(1)
        val adder = Thread { v.add("Old/Private", "late.txt", data(50), b) }
        h.onName = { if (Thread.currentThread() === adder) { sealed.countDown(); renamed.await() } }
        adder.start(); sealed.await()
        v.rename("Old", "New")
        renamed.countDown(); adder.join()
        assertArrayEquals(data(50), v.bytes(v.entry("New/Private/late.txt")!!))
        // One step later still: finished with the old path, then the folder moves, then it is put in the list.
        val late = v.entry("New/Private/late.txt")!!
        synchronized(v.lock) { v.byPath.remove(late.path); v.boxes.place(late.at("Old/Private/late.txt")); v.rebuildLocked() }
        assertArrayEquals(data(50), v.bytes(v.entry("New/Private/late.txt")!!))
        assertNull(v.entry("Old"))
    }

    /** A long job goes on after the folder has moved: what is left of it must not land beside it, the normal way. */
    @Test fun meantForAFolderThatMoved_itGoesNowhereElse() = with(renaming()) {
        v.rename("Old", "New")
        for (f in listOf({ v.add("Old/Private", "next.txt", data(60), b) }, { v.mkdir("Old/Private", "Sub", b) })) {
            assertTrue(runCatching { f() }.exceptionOrNull() is IOException)
        }
        assertNull(v.entry("Old"))
        // The same path may be used again for something normal.
        v.add("Old/Private", "normal.txt", data(61))
        assertNull(v.entry("Old/Private/normal.txt")!!.box)
    }

    @Test fun passwordChangedWhileTheFolderIsRenamed_onlyOneOfTheTwoCounts() {
        repeat(6) {
            val disk = base.copy()
            val (_, v) = open(disk)
            var calls = 0
            val r = runCatching { v.boxes.changePassword(v.box("Money"), p(PW), p(NEW), p(NEW)) { if (calls++ == 1) v.rename("Money", "Cash"); false } }
            assertTrue("$r", r.isFailure)
            val (_, w) = open(disk, unlock = false)
            val b = w.boxes.at("Cash")!!
            assertFalse(w.boxes.open(b, p(NEW)))
            assertTrue(w.boxes.open(b, p(PW)))
        }
    }

    // ------------------------------------------------------------ made at the wrong moment

    @Test fun renamedWhileItsPasswordIsMade_nothingIsEncrypted_andItSaysSo() {
        val (_, v) = open(base.copy())
        var once = false
        val r = runCatching { v.boxes.convert("Docs", p(NEW), p(NEW)) { if (!once) { once = true; v.rename("Docs", "Docs 2025") }; false } }
        assertTrue(r.isFailure)
        assertNull(v.entry("Docs"))
        assertNull(v.boxes.at("Docs"))
    }

    @Test fun parentRenamedWhileThePasswordIsMade_theOldOneDoesNotComeBack() {
        val (_, v) = open(base.copy())
        var once = false
        val r = runCatching { v.boxes.create("Docs", "Private", p(NEW), p(NEW)) { if (!once) { once = true; v.rename("Docs", "Docs 2025") }; false } }
        assertTrue(r.isFailure)
        assertNull(v.entry("Docs"))
    }

    @Test fun cancelledBeforeTheNewPasswordCounts_nothingChanges() {
        val s = CutStore(base.copy())
        var armed = false; var cancelled = false
        val h = object : BlobStore by s { override fun list(): List<BlobInfo> { if (armed) cancelled = true; return s.list() } }
        val v = Vault.openWithKeys(h, keys)
        val b = v.boxes.at("Money")!!
        armed = true
        assertTrue(runCatching { v.boxes.changePassword(b, p(PW), p(NEW), p(NEW)) { cancelled } }.exceptionOrNull() is CancelledException)
        armed = false
        assertTrue(v.boxes.open(b, p(PW)))
    }

    @Test fun aMoveThatIsRefused_movesNothing() {
        val (_, v) = open(base.copy())
        val before = v.descendants("").map { it.path }.sorted()
        assertTrue(runCatching { v.move(listOf("Docs", "Money"), "Trip/Private") }.isFailure)
        assertEquals(before, v.descendants("").map { it.path }.sorted())
    }

    // ------------------------------------------------------------ things that failed or were cut off

    @Test fun twoVaultObjects_neverRemoveBothCopies() {
        val disk = base.copy()
        val h = Hook(CutStore(disk))
        val old = Vault.openWithKeys(h, keys)
        val box = old.boxes.convert("Docs", p(NEW), p(NEW))
        val x = files.getValue("Docs/x.pdf")
        var met = false
        h.onName = { name ->
            // The encrypted copy just got its name; the vault is locked and opened again, and the new object goes on with the work.
            if (!met && disk.find(name)!!.data.size.toLong() == BoxFile.storedLength(x.size.toLong()) && !Thread.holdsLock(old.opLock)) {
                met = true
                old.boxes.closeAll()
                val v = Vault.openWithKeys(CutStore(disk), keys)
                assertTrue(v.boxes.open(v.boxes.at("Docs")!!, p(NEW)))
                assertTrue(v.boxes.encryptRest(v.boxes.at("Docs")!!).finished)
            }
        }
        old.boxes.encryptRest(box)
        assertTrue(met)
        assertArrayEquals(x, open(disk).second.let { it.bytes(it.entry("Docs/x.pdf")!!) })
    }

    @Test fun oneFileThatDoesNotFit_doesNotStopTheOthers() {
        val h = Hook(CutStore(MemDisk()))
        val v = Vault.create(h, RecoveryCode.generate())
        v.mkdir("", "Movies")
        for (i in 1..20) v.add("Movies", "film $i.mkv", data(if (i == 7) 300_000 else 10_000 + i))
        val b = v.boxes.convert("Movies", p(PW), p(PW))
        h.free = Vault.SPACE_MARGIN + 100_000
        val r = v.boxes.encryptRest(b)
        assertEquals(19, r.done)
        assertTrue(r.noSpace && !r.finished)
        assertEquals(listOf("film 7.mkv"), v.children("Movies").filter { it.box == null }.map { it.name })
        h.free = -1
        assertTrue(v.boxes.encryptRest(b).finished)
    }

    /** Killed after the encrypted copy of a file got its name, before the old one went. */
    private fun bothThere(): MemDisk {
        for (n in 1..300) {
            val disk = base.copy()
            val (s, v) = open(disk)
            s.steps = 0; s.fault = CutStore.Fault.CUT; s.at = n
            runCatching { v.boxes.encryptRest(v.boxes.convert("Docs", p(NEW), p(NEW))) }
            val after = disk.after(MemDisk.After.KILLED, Random(1))
            if (sealedX(after) != null && after.live().any { !it.name.startsWith(".") && it.data.size == X + BlobFooter.SIZE }) return after
        }
        throw AssertionError("the moment never came")
    }
    private val X = files.getValue("Docs/x.pdf").size
    private fun sealedX(d: MemDisk) = d.live().firstOrNull { !it.name.startsWith(".") && BoxFile.looksLike(it.data) && it.data.size.toLong() == BoxFile.storedLength(X.toLong()) }

    @Test fun encryptedCopyDamaged_theGoodOneIsShown() {
        val disk = bothThere()
        sealedX(disk)!!.let { it.data[30_000] = (it.data[30_000] + 1).toByte(); it.sureData = it.data.copyOf() }
        val (_, v) = open(disk)
        assertTrue(v.boxes.encryptRest(v.box("Docs")).finished)
        assertArrayEquals(files.getValue("Docs/x.pdf"), v.bytes(v.entry("Docs/x (2).pdf")!!))
    }

    @Test fun anOldCopyThatCannotBeDeletedAtFirst_doesNotKeepTheFolderFromEnding() {
        val h = Hook(CutStore(base.copy()))
        val v = Vault.openWithKeys(h, keys)
        val b = v.boxes.at("Money")!!
        assertTrue(v.boxes.open(b, p(PW)))
        val own = v.descendants("Money").map { it.path }.sorted()
        val blobs = b.blobs.keys.toSet()
        h.keep = { it in blobs }
        assertFalse(v.boxes.turnOff(b).finished)
        h.keep = null
        assertTrue(v.boxes.turnOff(b).finished)
        assertEquals(own, v.descendants("Money").map { it.path }.sorted())
        assertTrue(b.gone && v.boxes.at("Money") == null)
    }

    @Test fun aCopyThatWasCutOff_goesWithItsFolder() {
        var disk = base.copy()
        for (n in 1..300) {
            disk = base.copy()
            val (s, v) = open(disk)
            s.steps = 0; s.fault = CutStore.Fault.CUT; s.at = n
            runCatching { v.boxes.encryptRest(v.boxes.convert("Docs", p(NEW), p(NEW))) }
            disk = disk.after(MemDisk.After.KILLED, Random(1))
            if (disk.live().any { it.name.startsWith(".t-") && BoxFile.looksLike(it.data) && it.data.size > X }) break
        }
        open(disk).second.let { v -> v.boxes.encryptRest(v.box("Docs")); assertTrue(v.boxes.turnOff(v.box("Docs")).finished) }
        repeat(2) { disk.age(); open(disk) }
        assertEquals(emptyList<String>(), disk.live().map { it.name }.filter { it.startsWith(".t-") })
        assertNotNull(open(disk).second.entry("Docs/x.pdf"))
    }

    @Test fun twoFoldersOfOneName_leaveANormalFolderAlone() {
        val disk = base.copy()
        val (s, v) = open(disk)
        v.mkdir("", "Money (2)"); v.add("Money (2)", "plain.txt", data(5))
        val twin = BoxRecord.create("Money", passwordBytes(p(PW2))).first
        s.create(Rand.hex(10)).use { it.write(twin.bytes(keys.enc, v.salt)); it.sync() }
        val (_, w) = open(disk, unlock = false)
        assertEquals(setOf("Money", "Money (3)"), w.boxes.list().map { it.path }.filter { "Money" in it }.toSet())
        assertNotNull(w.entry("Money (2)/plain.txt"))
    }
}
