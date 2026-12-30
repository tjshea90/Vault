package com.tjshea.vault

import android.os.Binder
import android.os.Kernel
import android.os.ParcelFileDescriptor
import android.os.Sched
import android.widget.Toast
import com.tjshea.vault.core.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files

/** The reviewer's proofs on the real Edits.kt. Each states what SHOULD hold. */
class EditsRevTest {
    companion object {
        val root: File = Files.createTempDirectory("revcheck").toFile()
        @Volatile var isFull = false
        val app = VaultApp(object : File(root, "cache") { override fun getUsableSpace() = if (isFull) 100L else super.getUsableSpace() }, File(root, "nobackup")).also { VaultApp.app = it }
    }
    private val dir = File(root, "vault")
    private val pw = "a password".toCharArray()
    private lateinit var v: Vault
    private val late = File(root, "nobackup/edits/late")
    @Volatile private var free = 1L shl 40

    private inner class Store(val s: BlobStore) : BlobStore by s { override fun freeSpace() = free }

    @Before fun setUp() {
        BoxesQuick.on()
        root.listFiles()!!.forEach { it.deleteRecursively() }
        app.cacheDir.mkdirs(); app.noBackupFilesDir.mkdirs()
        Kernel.dead.clear(); Toast.said.clear(); Binder.pid = 1000; free = 1L shl 40; isFull = false
        v = Vault.create(Store(FileBlobStore(dir)), RecoveryCode.generate())
        add("", "note.txt", "old version"); add("", "other.txt", "untouched")
        v.boxes.create("", "Private", pw, pw)
        add("Private", "secret.txt", "old secret")
        app.vault = v; v.onStoredAnew = { a, b -> Edits.follow(v, a, b) }
    }
    @After fun tearDown() { for (p in given) runCatching { p.die() }; given.clear(); Sched.run(10_000_000); assertFalse("a working file is still there", Edits.busy()); app.vault = null; Sched.clear() }

    private val given = ArrayList<ParcelFileDescriptor>()
    private fun add(d: String, n: String, t: String) = v.importStream(d, n, ByteArrayInputStream(t.toByteArray()), t.length.toLong(), 1_000)
    private fun text(path: String): String = v.reader(v.entry(path) ?: throw AssertionError("no $path")).use { String(it.inputStream().readBytes()) }
    private fun all() = v.descendants("").filter { !it.isDir }.associate { it.path to text(it.path) }.toSortedMap()
    private fun say(s: String) = println("   $s: ${all()}; waiting: ${Edits.saves.waiting().map { (if (it.unfinished) "unfinished " else "whole ") + it.size + " bytes" }}")
    private fun step(ms: Long = 0) { Sched.run(ms); Thread.sleep(12) }

    /** As VaultProvider.openDocument does it (settle: everything told so far is done first). */
    private fun open(path: String, mode: String): ParcelFileDescriptor { step(); val e = v.entry(path)!!; return Edits.open(Edits.saves.codeFor(v, e), mode, v, e).also { given.add(it) } }
    private fun code(path: String) = Edits.saves.codeFor(v, v.entry(path)!!)
    private fun openLocked(code: String, mode: String): ParcelFileDescriptor { step(); return Edits.open(code, mode, null, null).also { given.add(it) } }
    private fun save(p: ParcelFileDescriptor, t: String) { p.write(0, t.toByteArray()); p.close(); step() }
    /** The disk is full: neither the vault nor the place for waiting saves takes anything. */
    private fun full(on: Boolean) {
        isFull = on
        if (on) { free = 100; late.deleteRecursively(); late.parentFile.mkdirs(); late.writeText("no room here") } else { free = 1L shl 40; late.delete() }
    }

    @Test fun a0_theHarnessWorks() {
        save(open("note.txt", "wt"), "version 2"); assertEquals("version 2", text("note.txt"))
        val p = open("note.txt", "rw"); assertEquals("version 2", String(p.readAll())); p.write(0, "VER".toByteArray()); step(); assertEquals("version 2", text("note.txt"))
        step(5_100); assertEquals("VERsion 2", text("note.txt")); p.close(); step()
        save(open("Private/secret.txt", "wt"), "secret 2"); assertEquals("secret 2", text("Private/secret.txt")); assertNotNull(v.entry("Private/secret.txt")!!.box)
        val q = open("note.txt", "wt"); q.write(0, "half".toByteArray()); q.die(); step(600)
        say("after a crash"); assertEquals("VERsion 2", text("note.txt")); assertEquals("half", text("note (unfinished save).txt"))
        val c = code("note.txt"); app.vault = null; save(openLocked(c, "wt"), "while locked"); assertEquals(1, Edits.saves.waiting().size)
        app.vault = v; Edits.deliver(v); assertEquals("while locked", text("note.txt"))
        step(1_000); assertFalse(Edits.busy())
    }

    /** S1: no room for the first save; Tj frees some space and saves again, with more in it. */
    @Test fun s1_anOlderSave_neverReplacesANewerOne() {
        val p = open("note.txt", "wt")
        full(true)
        save(p, "first try"); say("no room")
        full(false)
        save(open("note.txt", "wt"), "first try, and an hour of work"); say("saved again, there is room now")
        assertEquals("first try, and an hour of work", text("note.txt"))
        step(31_000); say("half a minute later")
        assertEquals("first try, and an hour of work", text("note.txt"))
    }

    /** The same while Vault is locked. */
    @Test fun s1b_theSameWhileLocked() {
        val c = code("note.txt"); open("note.txt", "wt").close(); step()
        app.vault = null
        val p = openLocked(c, "wt")
        full(true); save(p, "first try"); full(false)
        save(openLocked(c, "wt"), "first try, and an hour of work"); say("saved again")
        step(31_000)
        app.vault = v; Edits.deliver(v); say("unlocked")
        assertEquals("first try, and an hour of work", text("note.txt"))
    }

    /** S5: an encrypted folder is locked, Vault is open. A PDF app has the file open in place, another app saves it as a whole. */
    @Test fun s5_folderLocked_theOtherAppsSaveIsNotReplaced() {
        val c = code("Private/secret.txt")
        val x = open("Private/secret.txt", "rw")
        v.boxes.close(v.boxes.at("Private")!!)
        save(openLocked(c, "wt"), "the new text of the other app"); say("the other app saved")
        x.write(0, "OLD".toByteArray()); step(6_000); say("the first app changed a word")
        x.close(); step(1_000); say("and closed")
        assertTrue(v.boxes.open(v.boxes.at("Private")!!, pw)); Edits.deliver(v); say("folder opened")
        assertTrue("the other app's save is gone: ${all()}", all().values.any { it == "the new text of the other app" })
    }

    /** S6: one app has a file of an encrypted folder open in place, and a reader (the same app or another) reads it meanwhile. */
    @Test fun s6_aReaderNeverGetsZeros() {
        val x = open("Private/secret.txt", "rw")
        val e = v.entry("Private/secret.txt")!!
        val r = Edits.reading(code("Private/secret.txt"), e) ?: run { println("   read from the vault itself"); x.close(); step(1_000); return }
        assertEquals("old secret", String(r.readAll()))
        x.close(); step(1_000)
        val now = String(r.readAll())
        println("   the reader has now: ${now.map { it.code }}")
        r.close()
        assertEquals("old secret", now)
    }

    /** S7: an app with C code took the bare descriptor and keeps it open; one store fails for a moment. */
    @Test fun s7_afterAFailure_aFileStillOpenIsStillWatched() {
        val x = open("note.txt", "rw"); x.detachFd(); step()
        x.write(0, "ONE".toByteArray()); full(true); step(5_100); say("no room")
        full(false); step(31_000); say("there is room again")
        x.write(0, "TWO".toByteArray()); step(6_000); say("the next change, and a pause")
        x.write(0, "THREE".toByteArray()); x.reallyClose(); step(1_000); say("closed")
        assertEquals("THREEersion", text("note.txt"))
    }

    /** S8: two descriptors on one file, one of them closed with an error. */
    @Test fun s8_anErrorOfOne_doesNotDropWhatTheOtherSaved() {
        val x = open("note.txt", "rw")
        Binder.pid = 2000
        val y = open("note.txt", "rw"); y.closeWithError("no good"); step()
        x.write(0, "NEW".toByteArray()); x.close(); step(1_000); say("the first one closed properly")
        assertTrue("the save vanished: ${all()}", all().values.any { it.startsWith("NEW") })
    }

    /** S3: bare descriptor, the app dies in the middle, and is still being cleaned up by the kernel when Vault asks. */
    @Test fun s3_bareDescriptor_killedInTheMiddle() {
        val x = open("note.txt", "wt"); x.detachFd(); step()
        x.write(0, "ha".toByteArray())
        x.die() // its files are closed by the kernel; the process itself is gone a moment later
        step(3); Kernel.dead.add(1000); step(2_000); say("a moment later")
        assertEquals("old version", text("note.txt"))
    }

    /** S2: the disk fills up while the app writes. It gets an error, says "could not save", and closes its stream as every app does. */
    @Test fun s2_theDiskFillsUpWhileTheAppWrites() {
        val p = open("note.txt", "wt")
        p.write(0, "the first hal".toByteArray()) // here write() fails with ENOSPC in the app
        full(true)
        try { throw java.io.IOException("write failed: ENOSPC (No space left on device)") } catch (x: java.io.IOException) { println("   the app: could not save") } finally { p.close() }
        step(); say("the app closed its stream")
        full(false) // Tj frees some space, as the message asks for
        step(31_000); say("half a minute later")
        assertEquals("old version", text("note.txt"))
    }

    /** S10: an app writes a file anew in place, is held up for some seconds in the middle, and ends. */
    @Test fun s10_heldUpInTheMiddle_thenKilled() {
        val x = open("note.txt", "rw")
        x.truncate(0); x.write(0, "the new version, first ha".toByteArray()); step(6_000); say("held up in the middle")
        x.die(); step(1_000); say("killed")
        assertTrue("the old version is gone, the file holds a half one: ${all()}", all().values.any { it == "old version" })
        // Written anew to its end and closed: stored.
        val y = open("note.txt", "rw"); y.truncate(0); y.write(0, "a new and much longer version".toByteArray()); step(20_000); assertEquals("old version", text("note.txt")); y.close(); step(1_000)
        assertEquals("a new and much longer version", text("note.txt"))
    }

    /** The encryption of the folder is turned on while an app has a file of it open in place. */
    @Test fun s4_encryptedMeanwhile_inPlace() {
        v.mkdir("", "Papers"); add("Papers", "a.pdf", "old pdf")
        val x = open("Papers/a.pdf", "rw")
        val b = v.boxes.convert("Papers", pw, pw); assertTrue(v.boxes.encryptRest(b).finished)
        x.write(0, "NEW".toByteArray()); step(6_000); say("changed, 6 s later")
        x.close(); step(1_000); say("closed")
        assertEquals("NEW pdf", text("Papers/a.pdf"))
    }

    /** Turned off meanwhile; what Tj is told. */
    @Test fun s4b_turnedOffMeanwhile() {
        val p = open("Private/secret.txt", "wt")
        assertTrue(v.boxes.turnOff(v.boxes.at("Private")!!).finished)
        save(p, "typed for an hour"); say("saved")
        app.vault = null; step(1_000)
        v = Vault.openWithKeys(Store(FileBlobStore(dir)), v.keys); Edits.deliver(v); app.vault = v; say("locked, and opened again")
        assertTrue(all().values.any { it == "typed for an hour" })
    }

    /** Moved into the encrypted folder meanwhile. */
    @Test fun s4c_movedIntoTheEncryptedFolderMeanwhile() {
        save(open("note.txt", "wt"), "first save"); val c = code("note.txt")
        v.move(listOf("note.txt"), "Private")
        val o = Edits.entry(v, c); println("   the address leads to: ${o?.path}")
        save(Edits.open(c, "wt", null, null), "my secret thoughts"); say("saved again")
        assertTrue("not encrypted: ${v.entry("note.txt")?.path}", v.entry("note.txt") == null)
    }

    /** One app has two descriptors: it reads through one that it keeps, and saves, shorter than before, through the other. */
    @Test fun s11_shorterSaveThroughASecondDescriptor() {
        val a = open("note.txt", "rw")
        val b = open("note.txt", "rw"); b.truncate(0); b.write(0, "short".toByteArray()); b.close(); step(60_000); say("a minute after it was closed properly")
        a.die(); step(1_000); say("swiped away")
        assertEquals("short", text("note.txt"))
    }

    /** An app holds the file open in place; another one saves it anew; Vault locks; then the first one changes something. */
    @Test fun s12_overtaken_andThenLocked() {
        val x = open("note.txt", "rw")
        save(open("note.txt", "wt"), "the new version of the other app"); say("the other app saved")
        app.vault = null
        x.write(0, "OLD".toByteArray()); x.close(); step(6_000)
        app.vault = v; Edits.deliver(v); say("unlocked")
        assertTrue("the newer save is gone: ${all()}", all().values.any { it == "the new version of the other app" })
    }

    /** While Vault is locked: an in-place version that was overtaken waits as "unfinished"; then another app crashes with the same file. */
    @Test fun s13_aFragmentNeverReplacesAnotherSaveThatWaits() {
        val c = code("note.txt")
        val x = open("note.txt", "rw")
        app.vault = null
        save(openLocked(c, "wt"), "the new version of app 2"); say("locked, app 2 saved")
        x.write(0, "OLD".toByteArray()); x.close(); step(); say("app 1 is done, properly")
        val z = openLocked(c, "wt"); z.write(0, "ha".toByteArray()); z.die(); step(1_000); say("app 3 crashed after two letters")
        app.vault = v; Edits.deliver(v); say("unlocked")
        assertTrue("what app 1 saved is gone: ${all()}", all().values.any { it == "OLD version" })
    }

    /** The screen goes off, and the encrypted folder is locked, just when a save is in and its address is about to be noted. */
    @Test fun s14_lockedRightAfterTheSaveWentIn() {
        val c = code("Private/secret.txt")
        open("Private/secret.txt", "wt").close(); step()
        var once = true
        v.onChange = { if (once) { once = false; v.boxes.closeAll() } } // called right after the index was changed
        save(openLocked(c, "wt"), "first save"); v.onChange = null
        app.vault = null; v = Vault.openWithKeys(Store(FileBlobStore(dir)), v.keys); app.vault = v
        assertTrue(v.boxes.open(v.boxes.at("Private")!!, pw)); say("unlocked, folder opened again")
        save(openLocked(c, "wt"), "second save, with more in it"); say("the same editor saved again")
        assertEquals("second save, with more in it", text("Private/secret.txt"))
    }

    /** Vault is killed at that moment: the save is in, the note is still the one from before. */
    @Test fun s14b_killedRightAfterTheSaveWentIn() {
        val c = code("note.txt")
        open("note.txt", "wt").close(); step()
        val note = File(root, "nobackup/edits/open/$c"); assertTrue(note.isFile); val before = note.readBytes()
        save(openLocked(c, "wt"), "first save"); note.writeBytes(before)
        v = Vault.openWithKeys(Store(FileBlobStore(dir)), v.keys); app.vault = v; say("started again")
        save(openLocked(c, "wt"), "second save, with more in it"); say("the same editor saved again")
        assertEquals("second save, with more in it", text("note.txt"))
    }

    /** Vault is open but its place has no room (or the card has trouble) for one moment; then the file is opened again. */
    @Test fun s15_aSaveThatWaitsIsNotThrownAwayUnseen() {
        val p = open("note.txt", "wt")
        free = 100; save(p, "a new text, typed for an hour"); free = 1L shl 40; say("no room in the vault for a moment")
        val c = code("note.txt"); step(60_000); Edits.bringIn(c)
        val q = open("note.txt", "rw"); println("   opened again, the editor shows: \"${String(q.readAll())}\"")
        q.write(q.channel.size(), " + a word".toByteArray()); q.close(); step(); say("a word added and saved")
        app.vault = null; v = Vault.openWithKeys(Store(FileBlobStore(dir)), v.keys); Edits.deliver(v); app.vault = v; say("locked and unlocked")
        assertTrue("the first save is gone: ${all()}", all().values.any { it.startsWith("a new text, typed for an hour") })
    }
}
