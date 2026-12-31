package com.tjshea.vault

import android.app.Activity
import android.app.Instrumentation
import android.content.ComponentName
import android.content.Intent
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.tjshea.vault.core.BlobStore
import com.tjshea.vault.core.FileBlobStore
import com.tjshea.vault.core.RecoveryCode
import com.tjshea.vault.core.SaveBox
import com.tjshea.vault.core.Vault
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.random.Random

/**
 * Files opened in another app, changed and saved there (1.4.0): in every way editors do it, by an app in a process of its own
 * (TestEditorActivity), in normal and in encrypted folders; with that app ending in the middle, and with Vault locked meanwhile.
 */
@RunWith(AndroidJUnit4::class)
class EditTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val ctx = inst.targetContext
    private val app get() = VaultApp.app
    private val dir = File(ctx.filesDir, "edit-vault")
    private val code = RecoveryCode.generate()
    private lateinit var v: Vault
    private val pw = "correct horse battery"
    private val editor = ComponentName("com.tjshea.vault.test", "com.tjshea.vault.TestEditorActivity")
    @get:org.junit.Rule val timeout: org.junit.rules.Timeout = org.junit.rules.Timeout.seconds(150)

    private val old = "The quick brown fox jumps over the lazy dog."
    private val note = "Papers/note.txt"
    private val secret = "Private/diary.txt"

    @Before fun setUp() {
        dir.deleteRecursively()
        File(ctx.noBackupFilesDir, "edits").deleteRecursively()
        v = Vault.create(FileBlobStore(dir), code)
        v.boxes.create("", "Private", pw.toCharArray(), pw.toCharArray())
        put(note, old); put(secret, old); put("Papers/other.txt", "untouched")
        app.settings.treeUri = Uri.parse("content://com.android.externalstorage.documents/tree/primary%3Aedit")
        app.settings.askedAccess = true
        app.settings.setPin("1234", Settings.Secrets(code, v.keys))
        inst.runOnMainSync { app.unlocked(v) }
        settle()
        sh("logcat -c")
    }

    @After fun tearDown() {
        sh("am force-stop com.tjshea.vault.test")
        inst.runOnMainSync { app.lock() }
        settle()
        waitFor("the working files to go") { !Edits.busy() }
        app.settings.clearCache()
        ctx.getSharedPreferences("vault", 0).edit().clear().commit()
        File(ctx.noBackupFilesDir, "edits").deleteRecursively()
        dir.deleteRecursively()
    }

    private fun put(path: String, text: String) = path.substringAfterLast('/').let { n -> v.importStream(path.removeSuffix("/$n").takeIf { it != n } ?: "", n, ByteArrayInputStream(text.toByteArray()), text.toByteArray().size.toLong(), 1_600_000_000_000) }
    private fun settle() { inst.waitForIdleSync(); app.io.submit {}.get(60, TimeUnit.SECONDS); inst.waitForIdleSync() }
    private fun sh(c: String): String = ParcelFileDescriptor.AutoCloseInputStream(inst.uiAutomation.executeShellCommand(c)).use { String(it.readBytes()) }
    private fun waitFor(what: String, secs: Int = 30, ok: () -> Boolean) {
        val end = System.currentTimeMillis() + secs * 1000L
        while (System.currentTimeMillis() < end) { if (ok()) return; Thread.sleep(50) }
        throw AssertionError("timed out waiting for: $what; the vault has ${runCatching { all() }.getOrNull()}; the editor said ${sh("logcat -d -s TestEditor")}")
    }
    private fun text(path: String, x: Vault = v): String = ByteArrayOutputStream().also { o -> x.exportTo(x.entry(path) ?: error("no $path; there are ${x.descendants("").map { it.path }}"), o) }.toString("UTF-8")
    private fun all(x: Vault = v) = x.descendants("").filter { !it.isDir }.associate { it.path to text(it.path, x) }
    private fun stored() = File(dir, BlobStore.DATA_DIR).list()!!.size

    /** The number of an order: never the same twice, as the log may still hold what was said in the test before. */
    private companion object { var n = (System.currentTimeMillis() % 1_000_000).toInt() * 100 }
    /** Gives the editor an order; [path] hands it a file first. Returns the number of the order. */
    private fun order(how: String, text: String = "", path: String? = null, at: Int = 0, cut: Int = -1): Int {
        n++
        val i = Intent(Intent.ACTION_EDIT).setComponent(editor).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            .putExtra("how", how).putExtra("text", text).putExtra("at", at).putExtra("cut", cut).putExtra("n", n)
        if (path != null) i.setDataAndType(VaultProvider.addressFor(v, v.entry(path)!!, edit = true), "text/plain")
        ctx.startActivity(i)
        return n
    }
    /** What the editor said when it was done with order [k]. */
    private fun answer(k: Int): String {
        var l: String? = null
        waitFor("the editor's answer to order $k", 40) { l = sh("logcat -d -s TestEditor").lineSequence().firstOrNull { " end $k " in it }; l != null }
        return l!!.substringAfter("end $k ").substringAfter(' ')
    }
    private fun edit(how: String, text: String = "", path: String? = null, at: Int = 0, cut: Int = -1) = answer(order(how, text, path, at, cut))

    private fun lock() { inst.runOnMainSync { app.lock() }; settle() }
    private fun reopen(box: Boolean = false) {
        v = synchronized(Edits.STORE) { Vault.openWithKeys(FileBlobStore(dir), app.settings.openWithPin("1234")!!.keys, app.settings.readCache()).also { Edits.deliver(it) } }
        inst.runOnMainSync { app.unlocked(v) }
        if (box) openBox()
        settle()
    }
    private fun openBox() { assertTrue(v.boxes.open(v.boxes.at("Private")!!, pw.toCharArray())); Edits.deliver(v) }

    /** Nothing readable of what was edited lies anywhere in the app's own folders. */
    private fun noTraces(vararg words: String) {
        assertEquals(emptyList<String>(), ctx.cacheDir.list()!!.filter { it.startsWith("edit") })
        for (f in listOf(ctx.dataDir).flatMap { it.walkTopDown().filter { f -> f.isFile } }) {
            val s = runCatching { String(f.readBytes(), Charsets.ISO_8859_1) }.getOrNull() ?: continue
            if (f.path.contains(BlobStore.DATA_DIR) && !f.path.contains("Private")) continue // the vault itself: small texts are scrambled there
            for (w in words) assertFalse("$w in ${f.path}", w in s)
        }
    }

    // ------------------------------------------------------------ the ways to save

    @Test fun everyWayToSave_reachesTheVault_andTheAppReadsWhatItSaved() {
        val files = stored()
        for (path in listOf(note, secret)) {
            assertEquals("[$old]", edit("read", path = path).removePrefix("ok "))
            var now = old
            fun check(what: String, want: String, said: String, reads: Boolean = true) {
                now = want
                if (reads) { assertTrue("$what $path: $said", "ok [$want]" in said); assertTrue("$what $path: $said", "size=${want.length} can=2" in said) }
                waitFor("$what in $path: \"$want\"", 15) { text(path) == want }
                assertEquals("$what $path", mapOf(note to text(note), secret to text(secret), "Papers/other.txt" to "untouched"), all())
                waitFor("the older stored file to go", 10) { stored() == files }
                assertEquals(emptyList<String>(), ctx.cacheDir.list()!!.filter { it.startsWith("edit") })
            }
            check("whole", "written anew", edit("wt", "written anew"))
            check("whole, shorter", "short", edit("w", "short"))
            check("whole, both ways", "read and write", edit("rwt", "read and write"))
            check("added", "read and write, and more", edit("wa", ", and more"))
            check("in place, same length", "READ and write, and more", edit("rw", "READ"))
            check("in place, longer", "READ and write, and more!!", edit("rw", "!!", at = now.length))
            check("in place, cut", "READ it", edit("rw", "it", at = 5, cut = 5))
            check("the bare file", "from C", edit("detach", "from C"), reads = false)
            check("the bare file in place", "FROM C", edit("detachrw", "FROM"), reads = false)
            check("many in a row", "quick 12", edit("many", "quick"))
            if (path == secret) assertNotNull(v.entry(path)!!.box)
        }
        waitFor("the working files to go") { !Edits.busy() }
        assertEquals(0, File("/proc/self/fd").listFiles()!!.count { f -> runCatching { android.system.Os.readlink(f.path) }.getOrDefault("").contains("/edit-") })
        // As stored on the disk, seen by a vault opened anew.
        lock(); reopen(box = true)
        assertEquals(mapOf(note to "quick 12", secret to "quick 12", "Papers/other.txt" to "untouched"), all())
    }

    /** PDF apps change a file in place and keep it open for hours. */
    @Test fun aFileThatStaysOpen_isStoredWhenItsAppPauses() {
        assertTrue(edit("hold", "THE", note).startsWith("ok [THE quick"))
        assertEquals("not while it may still be writing", old, text(note))
        waitFor("the change to be stored", 12) { text(note).startsWith("THE quick") }
        // A second one opened by the same app is the same file.
        val said = edit("again", "SLOW ", at = 4)
        assertTrue(said, "held=THE SLOW  brown" in said)
        waitFor("the second change", 12) { text(note).startsWith("THE SLOW ") }
        // Cut shorter: only once it is closed.
        assertTrue(edit("hold", "x", cut = 3, at = 3).startsWith("ok [THEx]"))
        Thread.sleep(8_000)
        assertTrue(text(note).startsWith("THE SLOW "))
        val end = edit("release")
        assertTrue(end, end.startsWith("ok [THEx]"))
        assertEquals("THEx", text(note))
        assertEquals(3, all().size)
    }

    // ------------------------------------------------------------ an app that does not finish

    @Test fun anAppThatEndsInTheMiddle_neverHarmsTheFile() {
        for ((i, path) in listOf(note, secret).withIndex()) {
            val beside = path.replace(".txt", " (unfinished save).txt")
            // Read first: Android starts an app anew, with the same order, when it ends before its screen was there.
            edit("read", path = path)
            order("crash", "half of it")
            waitFor("what was written, next to the file") { v.entry(beside) != null }
            assertEquals("half of it", text(beside)); assertEquals(old, text(path))
            // The same in place, cut in half.
            edit("read", path = path)
            order("crash", "XX", at = 1, cut = 5)
            val second = beside.replace(".txt", " (2).txt")
            waitFor("the second one") { v.entry(second) != null }
            assertEquals("TXX q", text(second)); assertEquals(old, text(path))
            assertEquals(3 + 2 * (i + 1), all().size)
        }
        waitFor("the working files to go") { !Edits.busy() }
    }

    @Test fun anAppThatFails_orWritesNothing_changesNothing() {
        assertTrue(edit("nothing", path = note).startsWith("ok [$old]"))
        assertTrue(edit("error", "rubbish").startsWith("ok [$old]"))
        // Opened to be changed, looked at, and closed.
        assertTrue(edit("rw", "").startsWith("ok [$old]"))
        assertEquals(mapOf(note to old, secret to old, "Papers/other.txt" to "untouched"), all())
        // Never closed: nobody can say whether that was all of it, so the file stays and the save goes next to it.
        edit("forget", "forgotten")
        waitFor("the forgotten save") { all().size == 4 }
        assertEquals(old, text(note)); assertEquals("forgotten", text("Papers/note (unfinished save).txt"))
        // Killed while it had the file open, after its change was stored: nothing more to do.
        edit("hold", "THE", note)
        waitFor("the change", 12) { text(note).startsWith("THE") }
        order("die")
        waitFor("the working files to go") { !Edits.busy() }
        assertEquals(4, all().size)
    }

    // ------------------------------------------------------------ Vault locked meanwhile

    @Test fun savedWhileVaultIsLocked_itGoesInAtTheNextUnlock() {
        assertTrue(edit("read", path = note).startsWith("ok [$old]"))
        lock()
        val read = edit("read")
        assertTrue("read while locked: $read", read.startsWith("failed"))
        assertTrue(edit("rw", "THE").startsWith("failed"))
        val asked = edit("ask")
        assertTrue(asked, Regex("ok name=Document [0-9a-f]{4}\\.txt size=null can=2").containsMatchIn(asked))
        val said = edit("wt", "typed while zebralocked")
        assertTrue("saving works, reading back does not: $said", said.startsWith("failed") && "FileNotFound" in said)
        waitFor("the save to be kept") { Edits.saves.waiting().size == 1 }
        noTraces("zebralocked", "note.txt", "Papers")
        assertTrue(edit("ask").contains("size=23"))
        // Once more: the newest counts.
        edit("wt", "typed later, zebralocked")
        waitFor("the newest") { Edits.saves.waiting().singleOrNull()?.size == 24L }
        reopen()
        assertEquals("typed later, zebralocked", text(note)); assertEquals(0, Edits.saves.waiting().size)
        assertEquals(setOf(note, "Papers/other.txt"), all().keys)
        // The app goes on with the same file, as if nothing had been.
        assertTrue(edit("rw", "TYPED").startsWith("ok [TYPED later, zebralocked]"))
        assertEquals("TYPED later, zebralocked", text(note))
    }

    @Test fun lockedInTheMiddleOfASave() {
        val k = order("slow", "first half second half", note)
        waitFor("the save to begin") { Edits.busy() }
        Thread.sleep(500)
        lock()
        answer(k).let { assertTrue(it, it.startsWith("ok")) }
        waitFor("the save to be kept") { Edits.saves.waiting().size == 1 }
        reopen()
        assertEquals("first half second half", text(note))
        assertEquals(2, all().size)
    }

    @Test fun aFileKeptOpenInPlace_whileVaultLocksAndOpens() {
        edit("hold", "THE", note)
        lock()
        waitFor("the change to be kept", 12) { Edits.saves.waiting().size == 1 }
        edit("hold", "Q", at = 4) // it can still write; what it reads back is refused
        waitFor("the next one", 12) { Edits.saves.waiting().singleOrNull()?.let { it.time > 0 } == true && !SaveBox(File(ctx.noBackupFilesDir, "edits")).nothingWaits() }
        Thread.sleep(6_500)
        reopen()
        assertEquals("THE Quick", text(note).take(9))
        edit("hold", "BROWN", at = 10)
        waitFor("a change after that", 12) { text(note).startsWith("THE Quick BROWN") }
        edit("release")
        assertEquals("nothing next to it", 2, all().size)
    }

    @Test fun anEncryptedFolder_takesItsSaveWhenItIsOpened() {
        edit("read", path = secret)
        inst.runOnMainSync { app.lockBox(v, v.boxes.at("Private")!!) }
        assertTrue(edit("read").startsWith("failed"))
        edit("wt", "dear zebradiary")
        waitFor("the save to be kept") { Edits.saves.waiting().size == 1 }
        noTraces("zebradiary", "diary.txt", "Private")
        assertEquals("nothing in a normal folder", setOf(note, "Papers/other.txt"), all().keys)
        lock(); reopen()
        assertEquals(1, Edits.saves.waiting().size)
        assertEquals(setOf(note, "Papers/other.txt"), all().keys)
        openBox()
        assertEquals("dear zebradiary", text(secret)); assertNotNull(v.entry(secret)!!.box)
        assertEquals(0, Edits.saves.waiting().size)
        noTraces("zebradiary")
    }

    /** With the PIN, as Tj does it. */
    @Test fun theSaveIsThere_beforeTheVaultShows() {
        val base = TestTreeProvider.base(ctx).apply { deleteRecursively(); mkdirs() }
        File(base, "V").mkdirs()
        val tree = DocumentsContract.buildTreeDocumentUri(TestTreeProvider.AUTHORITY, "${TestTreeProvider.ROOT_ID}/V")
        lock()
        v = Vault.create(SafBlobStore(ctx.contentResolver, tree), code)
        put(note, old)
        app.settings.clearCache(); app.settings.treeUri = tree; app.settings.setPin("1234", Settings.Secrets(code, v.keys))
        inst.runOnMainSync { app.unlocked(v) }
        settle()
        edit("read", path = note)
        lock()
        edit("wt", "saved behind its back")
        waitFor("the save to be kept") { Edits.saves.waiting().size == 1 }
        val mon = inst.addMonitor(MainActivity::class.java.name, null, false)
        ctx.startActivity(Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
        val a = inst.waitForMonitorWithTimeout(mon, 15_000)!!
        inst.removeMonitor(mon)
        waitFor("the main screen") { app.onScreen }
        val said = java.util.concurrent.LinkedBlockingQueue<String>()
        var seen: String? = null
        inst.runOnMainSync { Unlock.withPin("1234") { x -> seen = app.vault?.let { text(note, it) }; said.add(x ?: "open") } }
        assertEquals("open", said.poll(30, TimeUnit.SECONDS))
        assertEquals("saved behind its back", seen)
        inst.runOnMainSync { a.finish() }
        lock()
        base.deleteRecursively()
    }

    // ------------------------------------------------------------ changes on Vault's side

    @Test fun movedRenamedOrDeletedMeanwhile_theSaveFindsItsFile() {
        edit("read", path = note)
        v.rename(note, "renamed.txt")
        assertTrue(edit("wt", "one").startsWith("ok [one]"))
        assertEquals("one", text("Papers/renamed.txt"))
        put(note, "another file with the old name")
        v.mkdir("", "Else"); v.move(listOf("Papers/renamed.txt"), "Else")
        assertTrue(edit("rw", "ONE").startsWith("ok [ONE]"))
        assertEquals("ONE", text("Else/renamed.txt")); assertEquals("another file with the old name", text(note))
        v.delete(listOf("Else/renamed.txt"))
        assertTrue(edit("read").startsWith("failed"))
        assertTrue(edit("wt", "back").startsWith("ok [back]"))
        assertEquals("back", text("Else/renamed.txt"))
        assertEquals(4, all().size)
        // Into the encrypted folder and out of it, while the app has it open: the saves go with it, and are never left in the open.
        v.move(listOf("Else/renamed.txt"), "Private")
        assertTrue(edit("wt", "in the folder").startsWith("ok [in the folder]"))
        assertEquals("in the folder", text("Private/renamed.txt")); assertNull(v.entry("Else/renamed.txt")); assertNotNull(v.entry("Private/renamed.txt")!!.box)
        v.move(listOf("Private/renamed.txt"), "Else")
        assertTrue(edit("rw", "NOW").startsWith("ok [NOWthe folder]"))
        assertEquals("NOWthe folder", text("Else/renamed.txt")); assertEquals(4, all().size)
    }

    /** Two apps have the same file; what the first one changed in it was made from what the second one replaced. */
    @Test fun twoAppsAtOnce_neitherSaveIsLost() {
        edit("hold", "", note)
        ctx.contentResolver.openOutputStream(VaultProvider.uriOf(note), "wt")!!.use { it.write("from the other app".toByteArray()) }
        waitFor("the other app's version") { text(note) == "from the other app" }
        edit("hold", "THE")
        edit("release")
        waitFor("the first app's version, next to it") { v.entry("Papers/note (other save).txt") != null }
        assertEquals("from the other app", text(note)); assertTrue(text("Papers/note (other save).txt").startsWith("THE quick"))
    }

    @Test fun noRoom_isSaidWhileTheAppStillHasTheText() {
        val small = object : BlobStore by v.store { override fun freeSpace() = 1L shl 20 }
        val w = Vault.openWithKeys(small, v.keys)
        inst.runOnMainSync { app.lock(); app.unlocked(w) }
        v = w
        val said = edit("wt", "no room for this", note)
        assertTrue(said, said.startsWith("failed") && "FileNotFound" in said)
        assertEquals(old, text(note))
    }

    // ------------------------------------------------------------ through Vault's place in Android's picker

    @Test fun pickedInAndroidsPicker_theSameHolds() {
        val r = ctx.contentResolver
        val u = VaultProvider.uriOf(note)
        r.openFileDescriptor(u, "rw")!!.use { p -> android.system.Os.pwrite(p.fileDescriptor, "THE".toByteArray(), 0, 3, 0); android.system.Os.ftruncate(p.fileDescriptor, 9) }
        r.openInputStream(u)!!.use { assertEquals("THE quick", String(it.readBytes())) }
        r.openOutputStream(u, "wa")!!.use { it.write(" fox".toByteArray()) }
        r.query(u, arrayOf("_size"), null, null, null)!!.use { c -> c.moveToFirst(); assertEquals(13, c.getInt(0)) }
        r.openOutputStream(u, "wt")!!.use { it.write("new".toByteArray()) }
        r.openInputStream(u)!!.use { assertEquals("new", String(it.readBytes())) }
        assertEquals("new", text(note)); assertEquals(2, all().filterKeys { it.startsWith("Papers") }.size)
        // A new file made there comes in as it is written, as before.
        val made = DocumentsContract.createDocument(r, DocumentsContract.buildDocumentUri(VaultProvider.AUTHORITY, "d:Papers"), "application/octet-stream", "big.bin")!!
        val b = Random(1).nextBytes(3_000_000)
        r.openOutputStream(made, "w")!!.use { it.write(b) }
        waitFor("the new file") { v.entry("Papers/big.bin")?.size == 3_000_000L }
        assertArrayEquals(b, ByteArrayOutputStream().also { v.exportTo(v.entry("Papers/big.bin")!!, it) }.toByteArray())
        // Never in an encrypted folder.
        assertTrue(runCatching { r.openFileDescriptor(VaultProvider.uriOf(secret), "rw")!!.close() }.isFailure)
    }

    // ------------------------------------------------------------ what other apps are asked

    private class Catch : Instrumentation.ActivityMonitor() {
        val got = java.util.concurrent.LinkedBlockingQueue<Intent>()
        override fun onStartActivity(i: Intent): Instrumentation.ActivityResult? {
            if (i.component?.packageName == "com.tjshea.vault") return null
            got.add(i)
            return Instrumentation.ActivityResult(Activity.RESULT_OK, null)
        }
    }

    @Suppress("DEPRECATION")
    @Test fun openWith_offersEditing_whereAFileCanBeEdited() {
        val mon = inst.addMonitor(MainActivity::class.java.name, null, false)
        ctx.startActivity(Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
        val a = inst.waitForMonitorWithTimeout(mon, 15_000)!!
        inst.removeMonitor(mon)
        val c = Catch()
        inst.addMonitor(c)
        val read = Intent.FLAG_GRANT_READ_URI_PERMISSION
        val write = Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        val hidden = Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS or Intent.FLAG_ACTIVITY_MULTIPLE_TASK
        val s = app.settings
        try {
            for ((name, first) in listOf("a.txt" to Intent.ACTION_VIEW, "a.docx" to Intent.ACTION_VIEW, "a.zip" to Intent.ACTION_VIEW, "a.pdf" to Intent.ACTION_EDIT, "a.png" to Intent.ACTION_EDIT, "a.mp4" to null, "a.mp3" to null, "a.epub" to null)) {
                val e = put(name, "x")
                inst.runOnMainSync { DefaultApps.ask(a, e) }
                val i = c.got.poll(5, TimeUnit.SECONDS)!!
                assertEquals(Intent.ACTION_CHOOSER, i.action)
                val t = i.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)!!
                val other = i.getParcelableArrayExtra(Intent.EXTRA_ALTERNATE_INTENTS)?.map { it as Intent }.orEmpty()
                assertTrue(name, t.flags and read != 0)
                if (first == null) {
                    assertEquals(name, Intent.ACTION_VIEW, t.action); assertEquals(name, 0, t.flags and write); assertEquals(name, 0, other.size); assertEquals(name, hidden, t.flags and hidden)
                    assertTrue(name, runCatching { ctx.contentResolver.openFileDescriptor(t.data!!, "rw")!!.close() }.isFailure)
                    assertTrue(name, runCatching { ctx.contentResolver.openFileDescriptor(t.data!!, "wt")!!.close() }.isFailure)
                    ctx.contentResolver.query(t.data!!, arrayOf("flags"), null, null, null)!!.use { q -> q.moveToFirst(); assertEquals(name, 0, q.getInt(0)) }
                    continue
                }
                assertEquals(name, first, t.action); assertEquals(name, 1, other.size)
                val both = listOf(t, other[0])
                assertEquals(name, setOf(Intent.ACTION_VIEW, Intent.ACTION_EDIT), both.map { it.action }.toSet())
                assertEquals(name, 1, both.map { it.data to it.type }.toSet().size)
                for (x in both) assertTrue(name, x.flags and write != 0 && x.flags and read != 0 && x.flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0)
                // What is only looked at leaves no card in the recent apps; what is edited keeps it, or Android would end it with everything in it.
                val look = first == Intent.ACTION_EDIT
                assertEquals(name, if (look) hidden else 0, both.first { it.action == Intent.ACTION_VIEW }.flags and hidden)
                assertEquals(name, 0, both.first { it.action == Intent.ACTION_EDIT }.flags and hidden)
                // An app that changes pictures is told to save to the same place; without that it asks where.
                val to = android.provider.MediaStore.EXTRA_OUTPUT
                assertEquals(name, if (name == "a.png") t.data else null, both.first { it.action == Intent.ACTION_EDIT }.getParcelableExtra<android.net.Uri>(to))
                assertFalse(name, both.first { it.action == Intent.ACTION_VIEW }.hasExtra(to))
            }
            // A default app is asked to show the file, also one that can edit; of a picture only looked at no card is left. It may save all the same.
            for ((g, name, flags) in listOf(Triple(DefaultApps.Group.IMAGE, "a.png", hidden), Triple(DefaultApps.Group.TEXT, "a.txt", 0))) {
                s.setOpener(g.name, editor.flattenToString(), "Test editor")
                inst.runOnMainSync { DefaultApps.open(a, v.entry(name)!!, emptyList()) }
                val i = c.got.poll(5, TimeUnit.SECONDS)!!
                assertEquals(editor, i.component); assertEquals(Intent.ACTION_VIEW, i.action); assertTrue(i.flags and write != 0); assertEquals(name, flags, i.flags and hidden)
            }
        } finally {
            inst.removeMonitor(c)
            inst.runOnMainSync { a.finish() }
        }
    }

    private fun texts(w: View): List<String> = when (w) {
        is TextView -> listOf(w.text.toString())
        is ViewGroup -> (0 until w.childCount).flatMap { texts(w.getChildAt(it)) }
        else -> emptyList()
    }

    /** Vault's own viewer shows the new version when Tj comes back from the editor. */
    @Test fun theViewer_showsWhatWasSaved() {
        val mon = inst.addMonitor(ViewerActivity::class.java.name, null, false)
        ctx.startActivity(ViewerActivity.intent(ctx, note, listOf(note)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        val a = inst.waitForMonitorWithTimeout(mon, 15_000)!!
        inst.removeMonitor(mon)
        fun shows(t: String): Boolean { var r = false; inst.runOnMainSync { r = texts(a.window.decorView).any { t in it } }; return r }
        waitFor("the old text") { shows(old) }
        app.externalLaunch = true
        edit("wt", "the new version", note)
        order("die")
        ctx.startActivity(Intent(ctx, ViewerActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
        waitFor("the new text") { shows("the new version") }
        inst.runOnMainSync { a.finish() }
    }

    /** Numbers for the notes: how long an app waits. */
    @Test fun howLongItTakes() {
        edit("read", path = note)
        for (mb in listOf(1, 20)) android.util.Log.i("VaultSpeed", "whole save of $mb MB: ${edit("big", "x", at = mb)}")
        val e = v.entry(note)!!
        assertEquals(20L shl 20, e.size)
        val t = System.nanoTime()
        val p = Edits.open(Edits.saves.codeFor(v, e), "rw", v, e)
        android.util.Log.i("VaultSpeed", "20 MB opened to be changed in place: ${(System.nanoTime() - t) / 1000000} ms")
        p.close()
        assertNull(v.entry("Papers/note (unfinished save).txt"))
    }
}
