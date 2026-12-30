package com.tjshea.vault.core

import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException

/**
 * An app has a file of the vault open and saves it after Vault itself stored that file anew somewhere else, or after an older save could not go
 * in. Found by the two reviews of 1.4.0 (research/edit_and_save_reviews).
 */
class SaveFollowTest {
    @get:Rule val tmp = TemporaryFolder()
    private lateinit var dir: File
    private lateinit var v: Vault
    private lateinit var box: SaveBox
    private lateinit var boxDir: File
    private val pw = "a password".toCharArray()

    @Before fun setUp() {
        Kdf.quickForTests = true
        dir = tmp.newFolder("vault")
        v = follow(Vault.create(FileBlobStore(dir), RecoveryCode.generate()))
        boxDir = tmp.newFolder("saves"); box = SaveBox(boxDir)
        v.mkdir("", "Papers")
        add("Papers", "diary.txt", "old text"); add("", "note.txt", "one")
        v.boxes.create("", "Private", pw, pw)
        add("Private", "secret.txt", "four")
    }

    /** As Edits.follow does it. */
    private fun follow(x: Vault) = x.also { it.onStoredAnew = { a, b -> val c = box.codeFor(x, a); if (box.has(c)) box.note(x, c, b) } }
    private fun add(dir: String, name: String, text: String) = v.importStream(dir, name, ByteArrayInputStream(text.toByteArray()), text.length.toLong(), 1_000)
    private fun text(path: String, x: Vault = v): String = x.reader(x.entry(path) ?: throw AssertionError("no $path; there are ${x.descendants("").map { it.path }}")).use { String(it.inputStream().readBytes()) }
    private fun files(x: Vault = v) = x.descendants("").filter { !it.isDir }.associate { it.path to text(it.path, x) }
    private fun giveOut(path: String): String = v.entry(path)!!.let { e -> box.codeFor(v, e).also { box.note(v, it, e) } }
    private fun again() = follow(Vault.openWithKeys(FileBlobStore(dir), v.keys)).also { b -> b.boxes.list().forEach { assertTrue(b.boxes.open(it, pw)) } }
    private fun put(c: String, text: String, time: Long = 5_000, kind: SaveBox.Kind = SaveBox.Kind.WHOLE) = box.put(c, ByteArrayInputStream(text.toByteArray()), text.length.toLong(), time, kind)
    private fun store(c: String, text: String, time: Long = 9_000, x: Vault = v) = box.store(x, c, text.length.toLong(), time) { ByteArrayInputStream(text.toByteArray()) }

    /** What Tj does with the file in Vault while the app has it open, and where it has to be afterwards. */
    private fun each(from: String, to: String, encrypted: Boolean, act: () -> Unit) {
        // Vault open when the app saves.
        val c = giveOut(from)
        store(c, "saved once before", 8_000)
        act()
        assertEquals("the address leads there", to, v.find(box.origin(v, c)!!)!!.path)
        assertEquals("the same address for the same file", c, box.codeFor(v, v.entry(to)!!))
        val n = files().size
        val e = store(c, "typed after that")
        assertEquals(to, e.path); assertEquals("typed after that", text(to)); assertEquals(encrypted, e.box != null)
        assertEquals("nothing beside it: ${files()}", n, files().size)
        // Locked when it saves again.
        put(c, "and once more", 10_000)
        val w = again()
        assertEquals(to, box.deliver(w).single().stored!!.path)
        assertEquals("and once more", text(to, w)); assertEquals(n, files(w).size); assertEquals(0, box.waiting().size)
        assertEquals(encrypted, w.entry(to)!!.box != null)
    }

    @Test fun movedIntoAnEncryptedFolder_theSavesAreEncrypted() = each("Papers/diary.txt", "Private/diary.txt", true) { v.move(listOf("Papers/diary.txt"), "Private") }
    @Test fun movedOutOfAnEncryptedFolder_theSavesFindIt() = each("Private/secret.txt", "Papers/secret.txt", false) { v.move(listOf("Private/secret.txt"), "Papers") }
    @Test fun itsFolderIsEncryptedAndRenamed() = each("Papers/diary.txt", "Hidden papers/diary.txt", true) { assertTrue(v.boxes.encryptRest(v.boxes.convert("Papers", pw, pw)).finished); v.rename("Papers", "Hidden papers") }
    @Test fun theEncryptionOfItsFolderIsTurnedOff() = each("Private/secret.txt", "Private/secret.txt", false) { assertTrue(v.boxes.turnOff(v.boxes.at("Private")!!).finished) }

    /** What waited before the file went into (or out of) an encrypted folder can still be opened after that. */
    @Test fun aSaveThatWaits_goesWithItsFile() {
        val c = giveOut("Papers/diary.txt"); put(c, "kept, no room")
        v.move(listOf("Papers/diary.txt"), "Private")
        assertTrue(box.encrypted(c))
        assertEquals("Private/diary.txt", box.deliver(v).single().stored!!.path); assertEquals("kept, no room", text("Private/diary.txt"))
        put(c, "kept again")
        v.move(listOf("Private/diary.txt"), "Papers")
        assertEquals("Papers/diary.txt", box.deliver(v).single().stored!!.path); assertEquals("kept again", text("Papers/diary.txt")); assertFalse("Private/diary.txt" in files())
    }

    @Test fun whenItsEncryptedFolderIsDeleted_theAddressIsGone_andNothingIsPutInTheOpen() {
        val c = giveOut("Private/secret.txt")
        assertFalse(box.gone(v, c))
        v.delete(listOf("Private"), withBoxes = true)
        assertTrue(box.gone(v, c)); assertNull(box.origin(v, c))
        put(c, "typed after that"); assertEquals(0, box.deliver(v).size)
        assertEquals(setOf("Papers/diary.txt", "note.txt"), files().keys)
    }

    /** An app saves the file while it is on its way into the encrypted folder: the newer version goes there. */
    @Test fun savedWhileItIsBeingMoved_theNewerVersionIsMoved() {
        val c = giveOut("note.txt")
        var once = true
        v.move(listOf("note.txt"), "Private", BoxWork(progress = { if (once) { once = false; store(c, "typed meanwhile") } }))
        assertFalse(once)
        assertEquals(mapOf("Papers/diary.txt" to "old text", "Private/secret.txt" to "four", "Private/note.txt" to "typed meanwhile"), files())
        store(c, "and after that"); assertEquals("and after that", text("Private/note.txt")); assertEquals(3, files().size)
        assertEquals(files(), files(again()))
    }

    /** And the other way round: it is moved, or deleted, while the new version is being stored. */
    @Test fun movedWhileItIsBeingSaved_theSaveGoesWhereItIsNow() {
        val c = giveOut("note.txt")
        var once = true
        box.store(v, c, 15, 9_000) { if (once) { once = false; Slow("typed meanwhile") { v.move(listOf("note.txt"), "Private") } } else ByteArrayInputStream("typed meanwhile".toByteArray()) }
        assertEquals(mapOf("Papers/diary.txt" to "old text", "Private/secret.txt" to "four", "Private/note.txt" to "typed meanwhile"), files())
        assertEquals("Private/note.txt", v.find(box.origin(v, c)!!)!!.path)
        once = true
        box.store(v, c, 15, 9_500) { if (once) { once = false; Slow("typed after del") { v.delete(listOf("Private/note.txt")) } } else ByteArrayInputStream("typed after del".toByteArray()) }
        assertEquals("typed after del", text("Private/note.txt")); assertEquals(files(), files(again()))
    }

    /** Content during the reading of which something happens. */
    private class Slow(text: String, val then: () -> Unit) : java.io.InputStream() {
        val b = text.toByteArray(); var at = 0
        override fun read(): Int = if (at == b.size) -1 else { if (at == 5) then(); b[at++].toInt() }
    }

    // ------------------------------------------------------------ cut off between two steps

    /** Killed when the new version is on the disk: before the old one went, and after that; the note is still the one from before. */
    @Test fun cutOffWhileItTakesTheOldOnesPlace_theAddressLeadsToTheNewestVersion() {
        var time = 9_000L
        for (p in listOf("note.txt", "Private/secret.txt")) for (deleted in listOf(true, false)) {
            val c = giveOut(p); val was = text(p); val n = File(boxDir, "open/$c")
            val old = File(dir, BlobStore.DATA_DIR + "/" + v.entry(p)!!.blob); val copy = old.readBytes()
            var note = ByteArray(0)
            box.store(v, c, 15, time++) { note = n.readBytes(); ByteArrayInputStream("the new version".toByteArray()) }
            n.writeBytes(note); if (!deleted) old.writeBytes(copy)
            v = again()
            assertEquals("the later one has the name", "the new version", text(p))
            assertEquals(p, v.find(box.origin(v, c)!!)!!.path)
            box.tidy(); assertEquals("and the file has the same address", c, box.codeFor(v, v.entry(p)!!))
            if (!deleted) { assertEquals(was, text(v.numbered(p, 2))); v.delete(listOf(v.numbered(p, 2))) }
            store(c, "and the next one", time++); assertEquals("and the next one", text(p)); assertEquals(3, files().size)
        }
    }

    /** The new version never got its place: the address still leads to the old one. */
    @Test fun whenTheNewVersionNeverGotThere_theAddressLeadsToTheOldOne() {
        val c = giveOut("note.txt")
        try { box.store(v, c, 3, 9_000) { object : java.io.InputStream() { override fun read(): Int = throw IOException("no") } }; fail() } catch (x: IOException) { assertEquals("no", x.message) }
        assertEquals("one", text("note.txt")); assertEquals("note.txt", v.find(box.origin(v, c)!!)!!.path); assertEquals(3, files().size)
        store(c, "newer"); assertEquals("newer", text("note.txt")); assertEquals(3, files(again()).size)
    }

    /** Its encrypted folder is locked in the very moment a save is in: the old version stays, and the next saves still find the file. */
    @Test fun lockedWhileItIsBeingStored() {
        val c = giveOut("Private/secret.txt")
        try { box.store(v, c, 9, 9_000) { Slow("typed now") { v.boxes.close(v.boxes.at("Private")!!) } }; fail() } catch (x: IOException) {}
        put(c, "typed now"); assertTrue(v.boxes.open(v.boxes.at("Private")!!, pw)); assertEquals("four", text("Private/secret.txt"))
        assertEquals("Private/secret.txt", box.deliver(v).single().stored!!.path); assertEquals("typed now", text("Private/secret.txt")); assertEquals(3, files().size)
    }

    // ------------------------------------------------------------ several saves that wait

    /** While a save could not go in, an app was given the old content: what that saves can't have the waiting one in it. Both are kept. */
    @Test fun aSaveNobodyHasSeen_isNeverReplaced() {
        for (open in listOf(true, false)) {
            val c = giveOut("note.txt")
            put(c, "typed for an hour", 5_000); box.olderGiven(c)
            assertEquals(1, box.waiting().size); assertFalse(box.waiting(c)!!.beside)
            if (open) store(c, "one, and a word") else { put(c, "one, and a word", 9_000); put(c, "one, and a word more", 9_100) }
            box.deliver(v)
            assertEquals(if (open) "one, and a word" else "one, and a word more", text("note.txt"))
            assertEquals("typed for an hour", text("note (other save).txt"))
            v.delete(listOf("note (other save).txt")); assertEquals(3, files().size); assertEquals(0, box.waiting().size)
        }
        // Nothing else was saved: it goes where it belongs.
        val c = giveOut("note.txt"); put(c, "typed", 9_900); box.olderGiven(c); box.deliver(v); assertEquals("typed", text("note.txt")); assertEquals(3, files().size)
    }

    @Test fun whatGoesBesideTheFile_neverTakesTheOnesPlaceThatWaitsAlready() {
        val c = giveOut("note.txt")
        put(c, "whole"); put(c, "ha", 5_001, SaveBox.Kind.UNFINISHED); put(c, "of another app", 5_002, SaveBox.Kind.OTHER); put(c, "hal", 5_003, SaveBox.Kind.UNFINISHED)
        assertEquals(4, box.waiting().size); SaveBox(boxDir).tidy(); assertEquals(4, box.waiting().size)
        assertEquals(4, box.deliver(v).size)
        assertEquals("whole", text("note.txt"))
        assertEquals(setOf("ha", "hal"), files().filterKeys { "unfinished" in it }.values.toSet()); assertEquals("of another app", text("note (other save).txt"))
    }

    @Test fun noRoomForIt_itIsNotEvenRead() {
        val c = giveOut("note.txt"); put(c, "kept")
        val full = follow(Vault.openWithKeys(object : BlobStore by v.store { override fun freeSpace() = 10L }, v.keys))
        var why: Throwable? = null
        assertEquals(0, box.deliver(full) { _, x -> why = x }.size); assertTrue(why is NoSpaceException); assertEquals(1, box.waiting().size)
        assertEquals("skipped", 0, box.deliver(v, { false }).size); assertEquals(1, box.deliver(v).size); assertEquals("kept", text("note.txt"))
    }

    // ------------------------------------------------------------ the notes themselves

    @Test fun aNoteTellsNothingByItsLength_andFitsOnlyItsOwnAddress() {
        add("Private", "a.txt", "x"); add("Private", "a much longer name of a file, as people give them now and then.txt", "y")
        val l = listOf("Private/a.txt", "Private/a much longer name of a file, as people give them now and then.txt").map { File(boxDir, "open/" + giveOut(it)).length() }
        assertEquals(l[0], l[1])
        val a = giveOut("note.txt"); val b = giveOut("Papers/diary.txt")
        File(boxDir, "open/$b").copyTo(File(boxDir, "open/$a"), overwrite = true)
        assertNull("a note in the place of another one opens nothing", box.origin(v, a))
        assertEquals("Papers/diary.txt", v.find(box.origin(v, b)!!)!!.path)
    }

    @Test fun whatWasUnderWayWhenVaultWasEnded_isKnownTheNextTime() {
        val a = giveOut("note.txt"); val b = giveOut("Papers/diary.txt")
        val m = box.begin(a); box.begin(b); box.begin(b)
        assertTrue(m.isFile); assertEquals("of this run", emptySet<String>(), box.cutOff())
        m.delete()
        val next = SaveBox(boxDir); next.begin(a)
        assertEquals(setOf(b), next.cutOff())
        next.tidy(System.currentTimeMillis() + 90L * 24 * 3600 * 1000)
        assertTrue("its note stays until it is told", next.has(b)); assertFalse(next.has(a)); assertEquals(setOf(b), next.cutOff())
        next.cutOffTold(b); assertEquals(emptySet<String>(), next.cutOff()); assertEquals(1, File(boxDir, "going").list()!!.size)
        // One nobody can say the name of any more is dropped.
        SaveBox(boxDir).run { begin(a) }; SaveBox(boxDir).run { assertEquals(setOf(a), cutOff()); tidy(); assertEquals(emptySet<String>(), cutOff()) }
    }
}
