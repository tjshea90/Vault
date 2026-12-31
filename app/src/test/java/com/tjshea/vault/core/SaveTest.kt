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
import java.io.File
import java.io.IOException
import java.io.InputStream
import kotlin.random.Random

private fun Vault.originOf(path: String) = entry(path)!!.let { Vault.Origin(it.blob!!, it.path, it.size, it.modified, it.box) }
private fun Vault.save(o: Vault.Origin, b: ByteArray, at: Long = 77_000) = save(o, ByteArrayInputStream(b), b.size.toLong(), at)

/** A file changed in another app, stored back: cut off at every step, the old or the new version is there, and every other file. */
class SaveCutTest : BoxCutBase() {
    @get:Rule val tmp = TemporaryFolder()

    private fun saved(what: String, path: String, new: ByteArray) {
        val o = Vault.openWithKeys(CutStore(base.copy()), keys).also { it.unlock() }.originOf(path)
        fun save(v: Vault) {
            val at = Vault.Origin(o.blob, o.path, o.size, o.modified, v.boxes.over(o.path))
            if (v.children(parentOf(path)).none { it.modified == 77_000L }) v.save(at, new)
        }
        cutEverywhere(what, ::save, ::save, end = files + (path to new), checkedEnd = true, replaced = mapOf(path to new))
    }

    /** As the base's, but after a kill between the new file's last step and the old one's end there may be both. */
    private fun cutEverywhere(what: String, act: (Vault) -> Unit, go: (Vault) -> Unit, end: Map<String, ByteArray>, checkedEnd: Boolean, replaced: Map<String, ByteArray>) {
        val v = Vault.openWithKeys(CutStore(base.copy()), keys).also { it.unlock() }
        act(v)
        val now = v.filesNow()
        if (checkedEnd) { assertEquals(end.keys, now.keys); for ((p, c) in end) assertArrayEquals(p, c, now.getValue(p)) }
        cutEverywhere(what, act, go, end = null, replaced = replaced)
    }

    @Test fun small() = saved("save a text", "a.txt", "changed".toByteArray())
    @Test fun big() = saved("save a big file", "Other/z.bin", Random(1).nextBytes(200_000))
    @Test fun inAnEncryptedFolder() = saved("save in an encrypted folder", "Money/tax.pdf", Random(2).nextBytes(70_000))
    @Test fun inAnEncryptedFolderBelowOne() = saved("save in one inside a folder", "Trip/Private/face.jpg", Random(3).nextBytes(10))

    /** The same for saves that waited while Vault was locked: put in at the next opening, and gone from there only then. */
    private fun late(what: String, path: String, new: ByteArray, unfinished: Boolean) {
        val made = tmp.newFolder("made-$what")
        SaveBox(made).run {
            val v = Vault.openWithKeys(CutStore(base.copy()), keys).also { it.unlock() }
            val c = codeFor(v, v.entry(path)!!)
            note(v, c, v.entry(path)!!)
            put(c, ByteArrayInputStream(new), new.size.toLong(), 77_000, if (unfinished) SaveBox.Kind.UNFINISHED else SaveBox.Kind.WHOLE)
        }
        val now = File(tmp.root, "now-$what")
        var fresh = true
        fun put(v: Vault) {
            if (fresh) { now.deleteRecursively(); made.copyRecursively(now) }
            var why: Throwable? = null
            SaveBox(now).run { deliver(v) { _, t -> why = t }; if (why != null) { assertEquals("still waiting after $why", 1, waiting().size); throw why!! } }
        }
        val beside = childPath(parentOf(path), Vault.besideName(path.substringAfterLast('/')))
        val v = Vault.openWithKeys(CutStore(base.copy()), keys).also { it.unlock() }
        put(v)
        val end = if (unfinished) files + (beside to new) else files + (path to new)
        v.filesNow().let { n -> assertEquals(end.keys, n.keys); for ((p, c) in end) assertArrayEquals(p, c, n.getValue(p)) }
        assertEquals(0, SaveBox(now).waiting().size)
        if (unfinished) cutEverywhere(what, { fresh = true; put(it) }, { fresh = false; put(it) }, end = null, added = mapOf(beside to new))
        else cutEverywhere(what, { fresh = true; put(it) }, { fresh = false; put(it) }, end = null, replaced = mapOf(path to new))
    }

    @Test fun late() = late("late", "Docs/x.pdf", Random(4).nextBytes(66_000), false)
    @Test fun lateInAnEncryptedFolder() = late("late, encrypted", "Money/tax.pdf", Random(5).nextBytes(66_000), false)
    @Test fun lateAndUnfinished() = late("late, unfinished", "Money/Sub/list.txt", Random(6).nextBytes(50), true)
}

class SaveTest {
    @get:Rule val tmp = TemporaryFolder()
    private lateinit var dir: File
    private lateinit var v: Vault
    private lateinit var code: String
    private lateinit var box: SaveBox
    private lateinit var boxDir: File
    private val pw = "a password".toCharArray()

    @Before fun setUp() {
        Kdf.quickForTests = true
        dir = tmp.newFolder("vault")
        code = RecoveryCode.generate()
        v = Vault.create(FileBlobStore(dir), code)
        boxDir = tmp.newFolder("saves")
        box = SaveBox(boxDir)
        add("", "note.txt", "one"); add("Docs", "letter.docx", "two"); add("Docs", "other.txt", "three")
        v.boxes.create("", "Private", pw, pw)
        add("Private", "secret.txt", "four"); add("Private/Sub", "deep.txt", "five")
    }

    private fun add(dir: String, name: String, text: String) = v.importStream(dir, name, ByteArrayInputStream(text.toByteArray()), text.length.toLong(), 1_000)
    private fun text(path: String, x: Vault = v) = x.reader(x.entry(path) ?: throw AssertionError("no $path; there are ${names(x)}")).use { String(it.inputStream().readBytes()) }
    private fun names(x: Vault = v) = x.descendants("").filter { !it.isDir }.map { it.path }.sorted()
    private fun again(open: Boolean = true) = Vault.openWithKeys(FileBlobStore(dir), v.keys).also { if (open) assertTrue(it.boxes.open(it.boxes.at("Private")!!, pw)) }
    private fun stored() = File(dir, BlobStore.DATA_DIR).list()!!.filter { !it.startsWith(".nomedia") }
    private val all = listOf("Docs/letter.docx", "Docs/other.txt", "Private/Sub/deep.txt", "Private/secret.txt", "note.txt")
    private fun giveOut(path: String, x: Vault = v): String = x.entry(path)!!.let { e -> box.codeFor(x, e).also { box.note(x, it, e) } }
    private fun put(c: String, text: String, time: Long = 5_000, unfinished: Boolean = false) = box.put(c, ByteArrayInputStream(text.toByteArray()), text.toByteArray().size.toLong(), time, if (unfinished) SaveBox.Kind.UNFINISHED else SaveBox.Kind.WHOLE)
    private fun fails(what: String, f: () -> Unit) { try { f() } catch (e: IOException) { return }; fail(what) }

    // ------------------------------------------------------------ into the open vault

    @Test fun aSave_takesThePlace_andLeavesOneStoredFile() {
        val n = stored().size
        for ((i, p) in listOf("note.txt", "Docs/letter.docx", "Private/secret.txt", "Private/Sub/deep.txt").withIndex()) {
            val was = v.entry(p)!!
            val e = v.save(v.originOf(p), "changed $i".toByteArray(), 9_000L + i)
            assertEquals(p, e.path); assertEquals("changed $i", text(p)); assertEquals(9_000L + i, v.entry(p)!!.modified)
            assertTrue(was.box === e.box); assertFalse(was.blob in stored()); assertTrue(e.blob!! in stored())
        }
        assertEquals(all, names()); assertEquals(n, stored().size)
        val w = again()
        assertEquals(all, names(w)); assertEquals("changed 0", text("note.txt", w)); assertEquals("changed 3", text("Private/Sub/deep.txt", w))
    }

    @Test fun aSaveInAnEncryptedFolder_isEncryptedAndHidden() {
        v.save(v.originOf("Private/secret.txt"), "the secret word".toByteArray())
        val w = again(open = false)
        assertFalse("Private/secret.txt" in names(w))
        for (f in File(dir, BlobStore.DATA_DIR).listFiles()!!) assertFalse(f.name, String(f.readBytes(), Charsets.ISO_8859_1).contains("the secret word"))
    }

    @Test fun whateverHappenedToTheFileMeanwhile_nothingIsLost() {
        val moved = v.originOf("Docs/letter.docx"); val renamed = v.originOf("note.txt"); val deleted = v.originOf("Docs/other.txt")
        val inside = v.originOf("Private/secret.txt")
        v.mkdir("", "New"); v.move(listOf("Docs/letter.docx"), "New"); v.rename("note.txt", "Note 2.txt"); v.delete(listOf("Docs/other.txt"))
        v.rename("Private/secret.txt", "s.txt")
        assertEquals("New/letter.docx", v.save(moved, "A".toByteArray()).path)
        assertEquals("Note 2.txt", v.save(renamed, "B".toByteArray()).path)
        assertEquals("Docs/other.txt", v.save(deleted, "C".toByteArray()).path) // it comes back
        assertEquals("Private/s.txt", v.save(inside, "D".toByteArray()).path)
        assertEquals(listOf("Docs/other.txt", "New/letter.docx", "Note 2.txt", "Private/Sub/deep.txt", "Private/s.txt"), names())
        for ((p, t) in listOf("New/letter.docx" to "A", "Note 2.txt" to "B", "Docs/other.txt" to "C", "Private/s.txt" to "D")) assertEquals(t, text(p, again()))
    }

    @Test fun anotherFileThatGotItsName_isNeverReplaced() {
        val o = v.originOf("note.txt")
        v.delete(listOf("note.txt")); add("", "note.txt", "a new and different one")
        assertEquals("note (2).txt", v.save(o, "saved".toByteArray()).path)
        assertEquals("a new and different one", text("note.txt")); assertEquals("saved", text("note (2).txt"))
        // Saved twice from two editors: the last one wins, as in any folder, when both know the file as it is now.
        v.save(v.originOf("note.txt"), "x".toByteArray()); v.save(v.originOf("note.txt"), "y".toByteArray())
        assertEquals("y", text("note.txt"))
    }

    @Test fun aSaveForAnEncryptedFolder_goesThereOrNowhere() {
        val o = v.originOf("Private/secret.txt")
        v.boxes.close(v.boxes.at("Private")!!)
        try { v.save(o, "late".toByteArray()); fail("stored in a locked folder") } catch (e: BoxLockedException) {}
        assertTrue(v.boxes.open(v.boxes.at("Private")!!, pw))
        assertEquals("four", text("Private/secret.txt"))
        v.delete(listOf("Private"), withBoxes = true)
        fails("stored in a folder that is gone") { v.save(o, "late".toByteArray()) }
        assertEquals(listOf("Docs/letter.docx", "Docs/other.txt", "note.txt"), names())
    }

    @Test fun lockedInTheMiddleOfASave_theOldVersionStays() {
        val o = v.originOf("Private/secret.txt")
        val b = v.boxes.at("Private")!!
        val n = stored().toSet()
        val input = object : InputStream() {
            var left = 3
            override fun read() = throw UnsupportedOperationException()
            override fun read(b2: ByteArray, off: Int, len: Int): Int { if (left-- == 0) return -1; if (left == 0) v.boxes.close(b); return 1000 }
        }
        try { v.save(o, input, 3000, 5); fail("saved") } catch (e: CancelledException) {} catch (e: BoxLockedException) {}
        assertTrue(v.boxes.open(b, pw))
        assertEquals("four", text("Private/secret.txt")); assertEquals(n, stored().toSet())
    }

    @Test fun aSaveThatBreaksOff_orIsShorterThanItSaid_changesNothing() {
        for (p in listOf("note.txt", "Private/secret.txt")) {
            val was = text(p); val before = stored().toSet()
            fails("a broken save") { v.save(v.originOf(p), object : InputStream() {
                var parts = 0
                override fun read() = throw UnsupportedOperationException()
                override fun read(b: ByteArray, off: Int, len: Int): Int { if (parts++ > 2) throw IOException("gone"); return len }
            }, 1 shl 20, 1) }
            fails("a short save") { v.save(v.originOf(p), ByteArrayInputStream(ByteArray(10)), 11, 1) }
            assertEquals(was, text(p)); assertEquals(before, stored().toSet())
        }
    }

    @Test fun anUnfinishedSave_goesNextToTheFile() {
        assertEquals("Docs/letter (unfinished save).docx", v.saveBeside(v.originOf("Docs/letter.docx"), ByteArrayInputStream("half".toByteArray()), 4, 1).path)
        assertEquals("two", text("Docs/letter.docx")); assertEquals("half", text("Docs/letter (unfinished save).docx"))
        assertEquals("Private/secret (unfinished save).txt", v.saveBeside(v.originOf("Private/secret.txt"), ByteArrayInputStream("half".toByteArray()), 4, 1).path)
        assertNotNull(v.entry("Private/secret (unfinished save).txt")!!.box)
        assertEquals("a (unfinished save)", Vault.besideName("a")); assertEquals(".hidden (unfinished save)", Vault.besideName(".hidden"))
    }

    // ------------------------------------------------------------ while locked

    @Test fun savedWhileLocked_goesInAtTheNextOpening() {
        val a = giveOut("note.txt"); val b = giveOut("Private/secret.txt")
        assertTrue(box.has(a)); assertTrue(box.has(b))
        put(a, "new one"); put(b, "new four")
        // Nothing of it can be read by anybody before.
        for (f in boxDir.walkTopDown().filter { it.isFile }) String(f.readBytes(), Charsets.ISO_8859_1).let { t ->
            for (x in listOf("new one", "new four", "note.txt", "secret.txt", "Private")) assertFalse("$x in ${f.name}", t.contains(x))
        }
        val w = again(open = false)
        assertEquals(listOf("note.txt"), box.deliver(w).map { it.name })
        assertEquals("new one", text("note.txt", w))
        assertEquals("the one for the locked folder waits", 1, box.waiting().size)
        assertTrue(w.boxes.open(w.boxes.at("Private")!!, pw))
        assertEquals("four", text("Private/secret.txt", w))
        assertEquals(listOf("secret.txt"), box.deliver(w).map { it.name })
        assertEquals("new four", text("Private/secret.txt", w)); assertEquals(0, box.waiting().size); assertEquals(0, box.deliver(w).size)
        assertEquals(all, names(w)); assertEquals(5_000, w.entry("note.txt")!!.modified)
        // The addresses go on working.
        assertEquals(w.entry("note.txt")!!.blob, box.origin(w, a)!!.blob)
        put(a, "newer", 6_000); box.deliver(w); assertEquals("newer", text("note.txt", w))
    }

    @Test fun theNewestSaveCounts_andAnUnfinishedOneNeverTakesItsPlace() {
        val a = giveOut("note.txt")
        put(a, "first", 1_000); put(a, "second", 2_000); put(a, "thi", 3_000, unfinished = true)
        assertEquals(2, box.waiting().size); assertEquals(6, box.waiting(a)!!.size)
        val w = again()
        assertEquals(listOf(false, true), box.deliver(w).map { it.beside })
        assertEquals("second", text("note.txt", w)); assertEquals("thi", text("note (unfinished save).txt", w))
        put(a, "old", 4_000); assertEquals(0, box.waiting().count { it.beside })
        // A newer one stored in the open vault: the one that waited is not wanted any more.
        box.store(w, a, 6, 5_000) { ByteArrayInputStream("newest".toByteArray()) }
        assertEquals(0, box.waiting().size); assertNull(box.waiting(a)); assertEquals("newest", text("note.txt", w))
    }

    @Test fun aFileKeepsItsAddress_whenItIsSavedAgainAndAgain() {
        for (p in listOf("note.txt", "Private/secret.txt")) {
            val c = giveOut(p)
            for (i in 1..4) {
                val e = v.save(box.origin(v, c)!!, "version $i".toByteArray(), 100L + i)
                box.note(v, c, e)
                assertEquals("a new address after save $i", c, box.codeFor(v, v.entry(p)!!))
                assertEquals("version $i", text(p))
            }
            val w = again()
            assertEquals(c, box.codeFor(w, w.entry(p)!!)); assertEquals(w.entry(p)!!.blob, box.origin(w, c)!!.blob)
        }
        assertEquals(5, names().size)
        box.tidy()
        assertEquals("two notes, and the two newest addresses for each", 6, File(boxDir, "open").list()!!.size)
        assertEquals(giveOut("note.txt"), box.codeFor(v, v.entry("note.txt")!!))
        assertFalse(giveOut("Docs/other.txt") == giveOut("note.txt"))
    }

    @Test fun deliveredBeforeAKill_isNotStoredTwice() {
        val a = giveOut("Docs/letter.docx")
        put(a, "saved", 5_000); put(a, "hal", 5_001, unfinished = true)
        val copy = tmp.newFolder("copy").also { boxDir.copyRecursively(it, overwrite = true) }
        val w = again()
        assertEquals(2, box.deliver(w).size)
        val end = names(w)
        // As if it was killed before the note was written and the late files removed.
        assertEquals(2, SaveBox(copy).deliver(w).size)
        assertEquals(end, names(w)); assertEquals("saved", text("Docs/letter.docx", w)); assertEquals(0, SaveBox(copy).waiting().size)
    }

    @Test fun aSaveThatWasChangedOrCut_neverGetsIn() {
        val a = giveOut("note.txt")
        put(a, "x".repeat(300_000))
        val f = File(boxDir, "late/$a.f")
        val good = f.readBytes()
        val rnd = Random(9)
        val at = (0 until 158).toList() + (0 until 60).map { BoxFile.HEAD + rnd.nextInt(good.size - BoxFile.HEAD) } + (good.size - 1)
        val seen = v.version
        for (i in at) {
            f.writeBytes(good.copyOf().also { it[i] = (it[i].toInt() xor (1 shl rnd.nextInt(8))).toByte() })
            val got = box.deliver(v)
            assertEquals("byte $i", 1, got.size); assertTrue("byte $i got in", got[0].damaged); assertFalse(f.exists())
            assertEquals("one", text("note.txt"))
        }
        for (len in listOf(0, 1, 100, BoxFile.HEAD - 1, BoxFile.HEAD, BoxFile.HEAD + 16, BoxFile.SEG, good.size - 1)) {
            f.writeBytes(good.copyOf(len)); assertTrue(box.deliver(v).single().damaged)
        }
        assertEquals(seen, v.version); assertEquals(all, names())
        // An unfinished one can't pass for a whole one, and one for this file can't be used for another.
        put(a, "part", unfinished = true)
        val u = File(boxDir, "late/$a.u"); u.renameTo(f); assertTrue(box.deliver(v).single().damaged)
        val b = giveOut("Docs/other.txt")
        put(a, "whole"); f.renameTo(File(boxDir, "late/$b.f")); assertTrue(box.deliver(v).single().damaged)
        assertEquals("three", text("Docs/other.txt")); assertEquals("one", text("note.txt"))
        put(a, "good"); assertFalse(box.deliver(v).single().damaged); assertEquals("good", text("note.txt"))
    }

    @Test fun anotherVault_opensNothingOfIt() {
        val a = giveOut("note.txt")
        put(a, "for the first vault")
        val other = Vault.create(FileBlobStore(tmp.newFolder("other")), RecoveryCode.generate())
        assertNull(box.origin(other, a)); assertEquals(0, box.deliver(other).size); assertEquals(1, box.waiting().size)
        assertEquals(1, box.deliver(v).size); assertEquals("for the first vault", text("note.txt"))
    }

    @Test fun whatFails_waitsOn() {
        val a = giveOut("note.txt")
        put(a, "later")
        val full = object : BlobStore by v.store { override fun freeSpace() = 10L }
        val w = Vault.openWithKeys(full, v.keys)
        val why = ArrayList<Throwable>()
        assertEquals(0, box.deliver(w) { _, t -> why.add(t) }.size)
        assertTrue(why.single() is NoSpaceException); assertEquals(1, box.waiting().size)
        assertEquals("one", text("note.txt", again()))
        assertEquals(1, box.deliver(v).size); assertEquals("later", text("note.txt"))
    }

    @Test fun whateverHappenedToTheFile_aLateSaveFindsAPlace() {
        val a = giveOut("note.txt"); val b = giveOut("Docs/letter.docx"); val c = giveOut("Private/secret.txt")
        v.rename("note.txt", "n.txt"); v.delete(listOf("Docs")); v.rename("Private", "Hidden")
        put(a, "A"); put(b, "B"); put(c, "C")
        val w = Vault.openWithKeys(FileBlobStore(dir), v.keys)
        assertTrue(w.boxes.open(w.boxes.at("Hidden")!!, pw))
        assertEquals(3, box.deliver(w).size)
        assertEquals(listOf("Docs/letter.docx", "Hidden/Sub/deep.txt", "Hidden/secret.txt", "n.txt"), names(w))
        assertEquals("A", text("n.txt", w)); assertEquals("B", text("Docs/letter.docx", w)); assertEquals("C", text("Hidden/secret.txt", w))
    }

    @Test fun notes_areTidiedUp_butNeverOneWithASaveThatWaits() {
        val now = System.currentTimeMillis()
        val a = giveOut("note.txt"); val b = giveOut("Docs/letter.docx"); val c = giveOut("Docs/other.txt")
        put(a, "waits")
        File(boxDir, "open").listFiles()!!.forEach { it.setLastModified(now - 40L * 24 * 3600 * 1000) }
        File(boxDir, "open/$c").setLastModified(now)
        File(boxDir, "late/.t-$b").writeText("half"); File(boxDir, "open/.t-$b").writeText("half"); File(boxDir, "late/${"0".repeat(24)}.f").writeText("nobody's")
        box.tidy(now)
        assertTrue(box.has(a)); assertFalse(box.has(b)); assertTrue(box.has(c))
        assertEquals(setOf("$a.f"), File(boxDir, "late").list()!!.toSet())
        assertEquals(1, box.deliver(v).size); assertEquals("waits", text("note.txt"))
        SaveBox(File(tmp.root, "none")).run { tidy(); assertEquals(0, waiting().size); assertFalse(has(a)) }
    }

    @Test fun addressesThatAreNone_reachNothing() {
        for (x in listOf("", "..", "../open/" + "a".repeat(16), "A".repeat(24), "a".repeat(25), "/etc/passwd")) {
            assertFalse(box.has(x)); assertNull(box.origin(v, x)); fails(x) { put(x, "x") }; fails(x) { box.note(v, x, v.entry("note.txt")!!) }
        }
        fails("a save for an address nobody was given") { put("a".repeat(24), "x") }
    }
}
