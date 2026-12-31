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

/** The real provider, the real Edits.kt, the real core. Each test states what has to hold. */
class ProviderTest {
    companion object {
        val root: File = Files.createTempDirectory("providercheck").toFile()
        @Volatile var isFull = false
        val app = VaultApp(object : File(root, "cache") { override fun getUsableSpace() = if (isFull) 100L else super.getUsableSpace() }, File(root, "nobackup")).also { VaultApp.app = it }
    }
    private val dir = File(root, "vault")
    private val pw = "a password".toCharArray()
    private lateinit var v: Vault
    private val pro = VaultProvider()
    private val given = ArrayList<ParcelFileDescriptor>()

    @Before fun setUp() {
        BoxesQuick.on(); Sched.real = false
        root.listFiles()!!.forEach { it.deleteRecursively() }
        app.cacheDir.mkdirs(); app.noBackupFilesDir.mkdirs()
        Kernel.dead.clear(); Toast.said.clear(); Binder.pid = 1000; isFull = false
        v = follow(Vault.create(FileBlobStore(dir), RecoveryCode.generate()))
        add("", "a.txt", "the letter"); add("", "other.txt", "untouched")
        v.boxes.create("", "Private", pw, pw)
        app.vault = v
    }
    @After fun tearDown() { for (p in given) runCatching { p.die() }; given.clear(); Sched.run(10_000_000); app.vault = null; Sched.clear(); VaultProvider.closeOpened() }

    private fun follow(x: Vault) = x.also { it.onStoredAnew = { a, b -> Edits.follow(x, a, b) } }
    private fun add(d: String, n: String, t: String) = v.importStream(d, n, ByteArrayInputStream(t.toByteArray()), t.length.toLong(), 1_000)
    private fun text(path: String): String = v.reader(v.entry(path) ?: throw AssertionError("no $path; there are ${all()}")).use { String(it.inputStream().readBytes()) }
    private fun all() = v.descendants("").filter { !it.isDir }.associate { it.path to text(it.path) }.toSortedMap()
    private fun say(s: String) = println("   $s: ${all()}; waiting: ${Edits.saves.waiting().size}")
    private fun step(ms: Long = 0) { Sched.run(ms); Thread.sleep(12) }
    /** Tj opens it in another app: DefaultApps.intentFor. */
    private fun give(path: String): String = VaultProvider.addressFor(v, v.entry(path)!!, edit = true).id.also { step() }
    private fun open(id: String, mode: String): ParcelFileDescriptor { step(); return pro.openDocument(id, mode, null).also { given.add(it) } }
    private fun save(id: String, t: String) { val p = open(id, "wt"); p.write(0, t.toByteArray()); p.close(); step() }
    private fun read(id: String) = String(open(id, "r").readAll())
    /** VaultApp.lockBox */
    private fun lockFolder() { v.boxes.close(v.boxes.at("Private")!!); VaultProvider.closeOpened(v.boxes.at("Private")!!) }

    @Test fun a0_works() {
        val x = give("a.txt"); assertEquals("the letter", read(x)); save(x, "the letter, longer"); assertEquals("the letter, longer", read(x)); assertEquals("the letter, longer", text("a.txt"))
        assertEquals(18L, pro.queryDocument(x, null).rows[0]["_size"])
        app.vault = null; VaultProvider.closeOpened(); save(x, "locked"); assertTrue(runCatching { read(x) }.isFailure); app.vault = v; Edits.deliver(v); assertEquals("locked", text("a.txt"))
        val d = pro.createDocument("d:", "text/plain", "new.txt"); val p = open(d, "w"); p.write(0, "through the pipe".toByteArray()); p.close(); Thread.sleep(300); assertEquals("through the pipe", text("new.txt"))
    }

    /** F9: opened from a normal folder, moved into the encrypted one, another file gets the old name, the encrypted folder is locked. */
    @Test fun f9_theOldPlaceHasAnotherFileNow() {
        val x = give("a.txt")
        assertEquals("the letter", read(x))
        v.move(listOf("a.txt"), "Private"); say("moved into the encrypted folder")
        save(x, "the letter, 2"); say("the editor saved")
        add("", "a.txt", "ANOTHER FILE OF THE SAME NAME")
        lockFolder(); println("   the encrypted folder is locked, Vault is open")
        println("   the editor reads: ${runCatching { read(x) }}")
        save(x, "SECRET: the letter, 3"); say("the editor saved again")
        assertTrue(v.boxes.open(v.boxes.at("Private")!!, pw)); Edits.deliver(v); say("the folder is opened")
        assertEquals("another file was overwritten", "ANOTHER FILE OF THE SAME NAME", text("a.txt"))
        assertEquals("SECRET: the letter, 3", text("Private/a.txt"))
    }

    /** F9b: the same between two encrypted folders. */
    @Test fun f9b_betweenTwoEncryptedFolders() {
        v.boxes.create("", "Second", pw, pw)
        add("Second", "b.txt", "one")
        val x = give("Second/b.txt")
        v.move(listOf("Second/b.txt"), "Private"); add("Second", "b.txt", "ANOTHER")
        lockFolder()
        save(x, "SECRET")
        assertTrue(v.boxes.open(v.boxes.at("Private")!!, pw)); Edits.deliver(v); say("opened again")
        assertEquals("ANOTHER", text("Second/b.txt")); assertEquals("SECRET", text("Private/b.txt"))
    }

    /** Only looked at, never noted: still read by its path; a renamed one is not. */
    @Test fun viewOnly_asBefore() {
        add("", "film.mp4", "a film")
        val x = VaultProvider.addressFor(v, v.entry("film.mp4")!!).id; step()
        assertEquals("a film", read(x)); assertTrue(runCatching { open(x, "wt") }.isFailure); assertTrue(runCatching { open(x, "rw") }.isFailure)
        app.vault = null; VaultProvider.closeOpened(); app.vault = v; assertTrue(runCatching { read(x) }.isFailure)
    }

    /** The note could not be written (no room for it): the app can read all the same, and is told when it wants to save. */
    @Test fun noRoomForTheNote() {
        Steps.full = true; Steps.notes = true
        try {
            val x = give("a.txt"); assertEquals("the letter", read(x))
            assertTrue(runCatching { open(x, "wt") }.exceptionOrNull() is java.io.FileNotFoundException)
        } finally { Steps.full = false; Steps.notes = false }
    }

    /** Encrypted while an editor has it, then locked: saves wait, and go into the folder when it is opened. */
    @Test fun encryptedAndLocked_thenSaved() {
        v.mkdir("", "Papers"); add("Papers", "p.txt", "paper"); val x = give("Papers/p.txt")
        val b = v.boxes.convert("Papers", pw, pw); assertTrue(v.boxes.encryptRest(b).finished)
        v.boxes.close(b); VaultProvider.closeOpened(b)
        assertTrue(runCatching { read(x) }.isFailure)
        save(x, "paper, changed"); assertEquals(1, Edits.saves.waiting().size)
        assertTrue(v.boxes.open(b, pw)); Edits.deliver(v); assertEquals("paper, changed", text("Papers/p.txt")); assertNotNull(v.entry("Papers/p.txt")!!.box)
    }

    /** Through Android's picker ("d:"): a new file through the pipe, saved again at once, and again. */
    @Test fun throughThePicker_newFile_savedAgainAtOnce() {
        val d = pro.createDocument("d:", "text/plain", "new.txt")
        val p = open(d, "w"); p.write(0, "one".toByteArray()); p.close()
        val q = open(d, "w"); q.write(0, "one two".toByteArray()); q.close(); step()
        Thread.sleep(300); say("two saves")
        save(d, "one two three"); say("three")
        assertEquals("one two three", text("new.txt")); assertEquals(3, all().size)
    }

    /** F9c: the address was ended by [Edits.follow] (no room for its note), the vault stays open, another file has the old name. */
    @Test fun f9c_theAddressWasEnded_andTheOldPlaceHasAnotherFile() {
        val x = give("a.txt")
        Steps.full = true; Steps.notes = true
        v.move(listOf("a.txt"), "Private")
        Steps.full = false; Steps.notes = false
        println("   has a note: ${Edits.saves.has(x.removePrefix("o:").substringBefore('.'))}")
        add("", "a.txt", "ANOTHER")
        println("   the editor reads ${runCatching { read(x) }}, saves: ${runCatching { save(x, "SECRET") }}"); say("then")
        assertEquals("ANOTHER", text("a.txt"))
    }

    /** What is only looked at and was renamed or moved meanwhile. */
    @Test fun viewOnly_renamed() {
        add("", "film.mp4", "a film")
        val x = VaultProvider.addressFor(v, v.entry("film.mp4")!!).id; step()
        v.rename("film.mp4", "movie.mp4"); println("   renamed: ${runCatching { read(x) }}")
        add("", "film.mp4", "another film"); println("   another one has its name: ${runCatching { read(x) }}")
        assertNotEquals("another film", runCatching { read(x) }.getOrNull())
        v.move(listOf("movie.mp4"), "Private"); assertTrue(runCatching { read(x) }.isFailure)
    }
}
