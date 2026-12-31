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

/** What the third review found in the fixes for the first two (research/edit_and_save_reviews/fixes.md). Each states what has to hold. */
class EditsMoreTest {
    private val root get() = EditsTest.root
    private val app get() = EditsTest.app
    private val dir get() = File(root, "vault")
    private val pw = "a password".toCharArray()
    private lateinit var v: Vault
    private val late get() = File(root, "nobackup/edits/late")
    private val notes get() = File(root, "nobackup/edits/open")
    private val going get() = File(root, "nobackup/edits/going")
    @Volatile private var free = 1L shl 40

    @Volatile private var trouble = false
    private inner class Store(val s: BlobStore) : BlobStore by s { override fun freeSpace() = free; override fun create(name: String): BlobOutput = if (trouble) throw java.io.IOException("I/O error") else s.create(name) }

    @Before fun setUp() {
        BoxesQuick.on()
        VaultApp.app = app
        root.listFiles()!!.forEach { it.deleteRecursively() }
        app.cacheDir.mkdirs(); app.noBackupFilesDir.mkdirs()
        Kernel.dead.clear(); Toast.said.clear(); Binder.pid = 1000; free = 1L shl 40; EditsTest.isFull = false; Steps.full = false; Steps.notes = false; Steps.hit = {}
        v = follow(Vault.create(Store(FileBlobStore(dir)), RecoveryCode.generate()))
        add("", "note.txt", "old version"); add("", "other.txt", "untouched")
        v.boxes.create("", "Private", pw, pw)
        add("Private", "secret.txt", "old secret")
        app.vault = v
    }
    @After fun tearDown() { for (p in given) runCatching { p.die() }; given.clear(); Sched.run(10_000_000); app.vault = null; Sched.clear() }

    private val given = ArrayList<ParcelFileDescriptor>()
    private fun follow(x: Vault) = x.also { it.onStoredAnew = { a, b -> Edits.follow(x, a, b) } }
    private fun add(d: String, n: String, t: String) = v.importStream(d, n, ByteArrayInputStream(t.toByteArray()), t.length.toLong(), 1_000)
    private fun text(path: String): String = v.reader(v.entry(path) ?: throw AssertionError("no $path; there are ${all()}")).use { String(it.inputStream().readBytes()) }
    private fun all() = v.descendants("").filter { !it.isDir }.associate { it.path to text(it.path) }.toSortedMap()
    private fun say(s: String) = println("   $s: ${all()}; waiting: ${Edits.saves.waiting().map { (if (it.beside) "beside " else "whole ") + it.size + " bytes" }}")
    private fun step(ms: Long = 0) { Sched.run(ms); Thread.sleep(12) }
    private fun code(path: String) = Edits.saves.codeFor(v, v.entry(path)!!)

    // ---- as VaultProvider does it
    private fun entryOf(code: String): Entry? { val x = app.vault ?: return null; val o = Edits.saves.origin(x, code) ?: return null; return x.find(o)?.takeIf { it.box === o.box } }
    /** Tj taps the file: DefaultApps.intentFor -> VaultProvider.addressFor(edit = true). */
    private fun tap(path: String): String { val e = v.entry(path)!!; val c = Edits.saves.codeFor(v, e); Edits.expect(v, c, e); step(); return c }
    private fun openAt(code: String, mode: String): ParcelFileDescriptor { step(); if (mode == "rw") Edits.before(code, true); val e = entryOf(code); return Edits.open(code, mode, app.vault.takeIf { e != null }, e).also { given.add(it) } }
    private fun open(path: String, mode: String) = openAt(tap(path), mode)
    private fun save(p: ParcelFileDescriptor, t: String) { p.write(0, t.toByteArray()); p.close(); step() }
    private fun reopen() { app.vault = null; v = follow(Vault.openWithKeys(Store(FileBlobStore(dir)), v.keys)); Edits.deliver(v); app.vault = v; Edits.deliver(v) }
    private fun openFolder() { assertTrue(v.boxes.open(v.boxes.at("Private")!!, pw)); Edits.deliver(v) }

    /** A move into the encrypted folder ends just between "the save is in" and the last note of its address. */
    @Test fun movedIntoTheEncryptedFolder_whileASaveIsNoted() {
        val c = tap("note.txt")
        var once = true
        v.onChange = { if (once && v.entry("note.txt")?.size == 10L) { once = false; Thread { v.move(listOf("note.txt"), "Private") }.apply { start(); join() } } }
        save(openAt(c, "wt"), "first save"); v.onChange = null
        say("saved, and moved into the encrypted folder")
        println("   the address leads to ${Edits.saves.origin(v, c)?.let { v.find(it)?.path ?: "(nothing; its old place is ${it.path}, encrypted folder: ${it.box?.path})" }}")
        save(openAt(c, "wt"), "my secret thoughts"); say("the same editor saved again")
        assertNull("the new text lies in a normal folder", v.entry("note.txt"))
        assertEquals("my secret thoughts", text("Private/note.txt"))
    }

    /** Vault was killed after the new version had its real name and before the old one went: two files. Tj taps the old one. */
    @Test fun twoFilesOneAddress() {
        val c = tap("note.txt")
        val keep = File(dir, ".data").listFiles()!!.filter { it.isFile }.associate { it.name to it.readBytes() }
        val oldBlob = v.entry("note.txt")!!.blob!!
        val p = openAt(c, "wt")
        // killed right before the old one is deleted: act it out by putting the old one back, and the note as it was then
        var noted: ByteArray? = null
        Steps.hit = { File(notes, c).let { if (it.isFile && noted == null && v.entry("note.txt")?.blob != oldBlob) noted = it.readBytes() } }
        v.onChange = { if (noted == null) noted = File(notes, c).readBytes() }
        save(p, "new version, saved"); Steps.hit = {}; v.onChange = null
        File(File(dir, ".data"), oldBlob).writeBytes(keep[oldBlob]!!)
        File(notes, c).writeBytes(noted!!)
        reopen(); say("after the kill, opened again")
        val old = v.descendants("").first { it.blob == oldBlob }.path
        val shown = tap(old)
        println("   Tj taps \"$old\" (${text(old)}); the app is given \"${entryOf(shown)?.path}\" (${entryOf(shown)?.let { text(it.path) }})")
        assertEquals(old, entryOf(shown)?.path)
    }

    /** One app writes the file anew in place and pauses in the middle; another one that only had it open closes it properly. */
    @Test fun aProperCloseOfSomebodyElse_whileItIsWrittenAnew() {
        val a = open("note.txt", "rw")
        Binder.pid = 2000
        val b = open("note.txt", "rw")
        Binder.pid = 1000
        a.truncate(0); a.write(0, "the fir".toByteArray()); step(50)
        b.close(); step(1_000); say("the other app closed it, the first one is in the middle")
        a.die(); step(1_000); say("the first app was killed")
        assertTrue("the old version is gone: ${all()}", all().values.any { it == "old version" })
    }

    /** The disk was full once while an app has the file open in place; then there is room, and another app saves properly. */
    @Test fun aCopyFromAFullDiskIsHandedOn() {
        val a = open("note.txt", "rw")
        EditsTest.isFull = true; a.write(0, "OLD".toByteArray()); step(); EditsTest.isFull = false
        step(60_000)
        Binder.pid = 2000
        val b = open("note.txt", "rw"); println("   the second app reads \"${String(b.readAll())}\"")
        b.write(0, "NEW version, long after there was room again".toByteArray()); b.close(); step(1_000); say("the second app saved and closed properly")
        a.close(); step(1_000); say("the first one closed too")
        assertEquals("NEW version, long after there was room again", text("note.txt"))
    }

    /** No room anywhere for a moment; the app asks for the file's date again and again (as an editor does that looks for changes). */
    @Test fun askingOftenUsesUpTheTries() {
        val c = tap("note.txt")
        val p = openAt(c, "wt")
        free = 100; late.deleteRecursively(); late.parentFile.mkdirs(); late.writeText("no room here")
        save(p, "typed for an hour")
        val works = Edits::class.java.getDeclaredField("works").apply { isAccessible = true }.get(Edits) as Collection<*>
        for (i in 1..60) { for (w in works.toList()) Edits::class.java.getDeclaredMethod("retry", w!!.javaClass).apply { isAccessible = true }.invoke(Edits, w); step(500) } // what settle does for each question
        free = 1L shl 40; late.delete(); println("   half a minute later there is room again")
        step(20 * 60_000); say("20 minutes later")
        assertEquals("typed for an hour", text("note.txt"))
    }

    /** The encrypted folder is gone (deleted, or its encryption turned off after this file was deleted) while an app still has a file of it open. */
    @Test fun savedAfterItsEncryptedFolderWasDeleted() {
        val p = open("Private/secret.txt", "wt")
        v.delete(listOf("Private"), withBoxes = true); step(1_000)
        Toast.said.clear(); save(p, "typed after that"); step(120_000)
        say("saved after the folder was deleted; Tj was told: ${Toast.said}")
        assertTrue("not told that it is kept and goes in", Toast.said.none { "goes in when you open it" in it })
    }

    /** Two apps save one file within half a second, the first through a bare descriptor (libraries in C do that): the later one has to win. */
    @Test fun theLaterSaveWins_alsoAfterABareOne() {
        val c = tap("note.txt")
        Binder.pid = 2001; val a = openAt(c, "wt")
        Binder.pid = 2002; val b = openAt(c, "wt")
        a.detachFd(); a.write(0, "FIRST, of app A".toByteArray()); a.reallyClose(); step(100)
        save(b, "SECOND, of app B"); step(5_000)
        say("both are done"); assertEquals("SECOND, of app B", text("note.txt"))
    }

    /** A save that waits for room is tried again and again, also when the file was opened once more in between. */
    @Test fun theNextTryIsNotForgotten() {
        for (again in listOf(false, true)) {
            val c = tap("note.txt"); val p = openAt(c, "wt")
            free = 100L; save(p, "typed, no room $again"); assertEquals(1, Edits.saves.waiting().size)
            step(10_000); if (again) runCatching { Edits.before(c, false); openAt(c, "wt").close() }
            step(1_000); free = 1L shl 40; step(3_000_000)
            say("50 minutes after there is room again (opened in between: $again)")
            assertEquals("still waits", 0, Edits.saves.waiting().size)
        }
    }

    /** Vault was ended in the middle of encrypting a folder, so the address did not go with its file; then two apps save, one with the old address, one with the new. */
    @Test fun aNoteIsWrittenOverByASecondAddress() {
        v.mkdir("", "Docs"); add("Docs", "b.txt", "b"); val c = tap("Docs/b.txt")
        val hook = v.onStoredAnew
        // What is left after such a kill and the next start: both copies, and the note of before.
        val plain = v.entry("Docs/b.txt")!!.blob!!; val bytes = File(dir, ".data/$plain").readBytes()
        v.onStoredAnew = null; v.boxes.encryptRest(v.boxes.convert("Docs", pw, pw)); File(dir, ".data/$plain").writeBytes(bytes)
        app.vault = null; v = follow(Vault.openWithKeys(Store(FileBlobStore(dir)), v.keys)); app.vault = v; assertTrue(v.boxes.open(v.boxes.at("Docs")!!, pw)); Edits.deliver(v)
        println("   goes on: " + v.boxes.encryptRest(v.boxes.at("Docs")!!).finished + " " + (hook != null))
        val x = tap("Docs/b.txt"); println("   the first app has $c, the second one $x")
        Binder.pid = 2002; val b = openAt(x, "wt")
        Binder.pid = 2001; save(openAt(c, "wt"), "of the first app"); step(1_000)
        save(b, "of the second app"); step(4_000_000)
        say("both saved; Tj was told ${Toast.said.takeLast(2)}")
        assertTrue("the second app's save is gone", all().values.any { it == "of the second app" })
    }
}
