package com.tjshea.vault

import android.app.Activity
import android.app.AlertDialog
import android.app.Instrumentation
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.net.Uri
import android.provider.DocumentsContract
import android.widget.GridView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.tjshea.vault.core.Entry
import com.tjshea.vault.core.FileBlobStore
import com.tjshea.vault.core.RecoveryCode
import com.tjshea.vault.core.Vault
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlin.random.Random

/**
 * Clean when closed (1.2.0): when Vault locks or is closed, nothing about its files is left in the app, in other
 * apps' hands or on the screen, and not one stored byte has changed. And the default apps.
 */
@RunWith(AndroidJUnit4::class)
class CleanCloseTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val ctx = inst.targetContext
    private val app get() = VaultApp.app
    private val dir = File(ctx.filesDir, "clean-vault")
    private val code = RecoveryCode.generate()
    private lateinit var v: Vault
    private var main: Activity? = null
    @get:org.junit.Rule val timeout: org.junit.rules.Timeout = org.junit.rules.Timeout.seconds(150)

    /** A word in every file name, folder name and file content: found anywhere outside the vault, it is a trace. */
    private val mark = "zebrasecret"

    private fun jpeg(hue: Float): ByteArray {
        val b = Bitmap.createBitmap(900, 700, Bitmap.Config.ARGB_8888)
        Canvas(b).drawColor(Color.HSVToColor(floatArrayOf(hue, 0.6f, 0.9f)))
        return ByteArrayOutputStream().also { b.compress(Bitmap.CompressFormat.JPEG, 90, it) }.toByteArray()
    }

    private val made = LinkedHashMap<String, ByteArray>()

    @Before fun setUp() {
        dir.deleteRecursively()
        ctx.cacheDir.listFiles()?.forEach { it.deleteRecursively() }
        v = Vault.create(FileBlobStore(dir), code)
        fun add(d: String, n: String, b: ByteArray) { v.importStream(d, n, ByteArrayInputStream(b), b.size.toLong(), 1_600_000_000_000 + n.length); made[if (d.isEmpty()) n else "$d/$n"] = b }
        for (i in 1..12) add("$mark photos", "$mark $i.jpg", jpeg(i * 25f) + "$mark $i".toByteArray())
        add("", "$mark notes.txt", "$mark hello".repeat(50).toByteArray())
        add("$mark films/old", "$mark clip.mp4", Random(1).nextBytes(3_000_000))
        add("", "$mark data.zip", Random(2).nextBytes(1_300_000))
        for ((i, n) in listOf(0, 1, 2047, 2048, 65_536, (1 shl 20) - 1, 1 shl 20, (1 shl 20) + 1, (1 shl 20) + (1 shl 18) + 1).withIndex()) add("$mark sizes", "$mark $n.bin", Random(10 + i).nextBytes(n))
        app.settings.treeUri = Uri.parse("content://com.android.externalstorage.documents/tree/primary%3Aclean")
        app.settings.askedAccess = true
        app.settings.setPin("1234", Settings.Secrets(code, v.keys))
        app.settings.grid = false
        inst.runOnMainSync { app.unlocked(v) }
        settle()
    }

    @After fun tearDown() {
        inst.runOnMainSync { app.lock() }
        main?.let { m -> m.finish(); waitFor("the screen to go") { m.isDestroyed } }
        settle()
        app.settings.clearCache()
        ctx.getSharedPreferences("vault", 0).edit().clear().commit()
        dir.deleteRecursively()
    }

    /** Waits until everything Vault was asked to do off the main thread is done. */
    private fun settle() {
        inst.waitForIdleSync()
        app.io.submit {}.get(30, TimeUnit.SECONDS)
        inst.waitForIdleSync()
    }

    private fun waitFor(what: String, ok: () -> Boolean) {
        val end = System.currentTimeMillis() + 15_000
        while (System.currentTimeMillis() < end) {
            var r = false
            inst.runOnMainSync { r = ok() }
            if (r) return
            Thread.sleep(50)
        }
        throw AssertionError("timed out waiting for: $what")
    }

    private fun sha(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).toList()

    /** Every stored file as it is on the disk: name, time and exact bytes. */
    private fun stored() = dir.walkTopDown().filter { it.isFile }.associate { it.relativeTo(dir).path to (it.lastModified() to sha(it.readBytes())) }

    private fun reopen(): Vault {
        val nv = Vault.openWithKeys(FileBlobStore(dir), app.settings.openWithPin("1234")!!.keys, app.settings.readCache())
        inst.runOnMainSync { app.unlocked(nv) }
        return nv
    }

    private fun content(vault: Vault, path: String) = ByteArrayOutputStream().also { vault.exportTo(vault.entry(path)!!, it) }.toByteArray()

    /** The app's own files (outside the test vault) that hold the mark in their name or, as text, in their content. */
    private fun tracesInTheApp(): List<String> {
        val root = ctx.dataDir
        return root.walkTopDown().onEnter { it != dir }.filter { it.isFile }.filter { f ->
            f.path.contains(mark) || runCatching {
                val b = f.readBytes()
                String(b, Charsets.ISO_8859_1).contains(mark) || String(b, Charsets.UTF_16LE).contains(mark)
            }.getOrDefault(false)
        }.map { it.relativeTo(root).path }.toList()
    }

    private fun startMain(): Activity {
        val mon = inst.addMonitor(MainActivity::class.java.name, null, false)
        ctx.startActivity(Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
        val a = inst.waitForMonitorWithTimeout(mon, 15_000)!!
        inst.removeMonitor(mon)
        waitFor("the main screen") { a.hasWindowFocus() }
        main = a
        return a
    }

    private fun tap(name: String) = inst.runOnMainSync {
        val g = main!!.findViewById<GridView>(R.id.grid)
        val pos = (0 until g.adapter.count).first { (g.adapter.getItem(it) as Entry).name == name }
        g.performItemClick(g.getChildAt(pos - g.firstVisiblePosition), pos, pos.toLong())
    }

    // ------------------------------------------------------------ the vault stays as it is, the traces go

    @Test fun openingAndLockingManyTimes_changesNoStoredByte_andLeavesNoTrace() {
        val before = stored()
        // What 1.1.1 kept: sealed pictures in the cache, and an index cut off while it was written.
        File(ctx.cacheDir, "thumbs").mkdirs()
        for (i in 0 until 40) File(ctx.cacheDir, "thumbs/${"%020x".format(i)}.t").writeBytes(Random(i).nextBytes(9000))
        File(ctx.noBackupFilesDir, "index.tmp").writeBytes(ByteArray(500))
        var cur = v
        for (round in 1..20) {
            for (e in cur.descendants("").filter { Thumbs.canHave(it) && it.name.endsWith(".jpg") }) assertNotNull(Thumbs.get(cur, e))
            val clip = cur.entry("$mark films/old/$mark clip.mp4")!!
            val u = VaultProvider.addressFor(cur, clip)
            ctx.contentResolver.openInputStream(u)!!.use { assertEquals(sha(made["$mark films/old/$mark clip.mp4"]!!), sha(it.readBytes())) }
            inst.runOnMainSync { app.lock() }
            settle()
            assertEquals("cache after lock $round", 0, ctx.cacheDir.list()!!.size)
            assertFalse(File(ctx.noBackupFilesDir, "index.tmp").exists())
            assertNull(Thumbs.cached(clip))
            for (e in cur.descendants("").filter { Thumbs.canHave(it) }) assertNull("a picture stayed in memory", Thumbs.cached(e))
            cur = reopen()
        }
        inst.runOnMainSync { app.lock() }
        settle()
        assertEquals("stored files changed", before, stored())
        assertEquals("traces in the app", emptyList<String>(), tracesInTheApp())
        // And everything opens as it was, also with the recovery code alone.
        val r = Vault.openWithCode(FileBlobStore(dir), code)
        assertEquals(made.keys, r.descendants("").filter { !it.isDir }.map { it.path }.toSet())
        for ((p, b) in made) assertArrayEquals(p, b, content(r, p))
    }

    /** A picture that was still being made when Vault locked is not kept. */
    @Test fun picturesFinishedAfterTheLock_areNotKept() {
        val e = v.entry("$mark photos/$mark 1.jpg")!!
        inst.runOnMainSync { app.lock() }
        assertNotNull(Thumbs.get(v, e))
        assertNull(Thumbs.cached(e))
    }

    // ------------------------------------------------------------ what other apps get

    @Test fun otherApps_getAnAddressAndANameThatSayNothing_andLoseItAtLock() {
        val path = "$mark films/old/$mark clip.mp4"
        val u = VaultProvider.addressFor(v, v.entry(path)!!)
        assertFalse(Uri.decode(u.toString()).contains(mark))
        assertFalse(Uri.decode(u.toString()).contains("films"))
        assertTrue(u.toString().endsWith(".mp4"))
        assertEquals("the same file keeps its address, so a player can resume", u, VaultProvider.addressFor(v, v.entry(path)!!))
        assertEquals("video/mp4", ctx.contentResolver.getType(u))
        ctx.contentResolver.query(u, null, null, null, null)!!.use { c ->
            assertTrue(c.moveToFirst())
            for (i in 0 until c.columnCount) assertFalse("${c.getColumnName(i)} says ${c.getString(i)}", c.getString(i).orEmpty().contains(mark))
            assertEquals("Video.mp4", c.getString(c.getColumnIndex("_display_name")))
            assertEquals(3_000_000L, c.getLong(c.getColumnIndex("_size")))
        }
        for (m in listOf("w", "wt", "rw", "wa")) try { ctx.contentResolver.openFileDescriptor(u, m)!!.close(); fail("opened with $m") } catch (_: Exception) {}
        for (op in listOf<() -> Unit>(
            { DocumentsContract.deleteDocument(ctx.contentResolver, u) },
            { DocumentsContract.renameDocument(ctx.contentResolver, u, "x.mp4") },
        )) runCatching { op() }
        assertArrayEquals(made[path], content(v, path))
        // Being read while Vault locks: nothing more comes, and the address is dead, also after the next unlock.
        val pfd = ctx.contentResolver.openFileDescriptor(u, "r")!!
        inst.runOnMainSync { app.lock() }
        settle()
        try { android.system.Os.pread(pfd.fileDescriptor, ByteArray(100), 0, 100, 2_000_000); fail("still readable after the lock") } catch (_: android.system.ErrnoException) {}
        pfd.close()
        val nv = reopen()
        try { ctx.contentResolver.openFileDescriptor(u, "r")!!.close(); fail("the old address still opens") } catch (_: java.io.FileNotFoundException) {}
        assertEquals(u, VaultProvider.addressFor(nv, nv.entry(path)!!))
        ctx.contentResolver.openInputStream(u)!!.use { assertEquals(sha(made[path]!!), sha(it.readBytes())) }
    }

    // ------------------------------------------------------------ closing and leaving

    @Test fun closingVault_locksAtOnce_evenWhileAnotherAppReads_butLeavingItForThatAppDoesNot() {
        app.settings.lockDelayMs = 15 * 60_000L
        val m = startMain()
        val pfd = ctx.contentResolver.openFileDescriptor(VaultProvider.addressFor(v, v.entry("$mark films/old/$mark clip.mp4")!!), "r")!!
        inst.runOnMainSync { app.externalLaunch = true; m.moveTaskToBack(true) }
        Thread.sleep(2500)
        assertNotNull("only in the background: the player goes on", app.vault)
        assertEquals(100, android.system.Os.pread(pfd.fileDescriptor, ByteArray(100), 0, 100, 1_000_000))
        // Swiped out of the recent apps: Android removes the task (the same call the recents screen ends in).
        ctx.getSystemService(android.app.ActivityManager::class.java).appTasks.forEach { it.finishAndRemoveTask() }
        waitFor("the lock") { app.vault == null }
        try { android.system.Os.pread(pfd.fileDescriptor, ByteArray(100), 0, 100, 2_000_000); fail("still readable") } catch (_: android.system.ErrnoException) {}
        pfd.close()
    }

    @Test fun windowsOverTheScreen_closeAtLock_andLateReportsWaitForThePin() {
        val m = startMain()
        val open = ArrayList<AlertDialog>()
        inst.runOnMainSync {
            open.add(Ui.message(m, "$mark clip.mp4", "Where: Vault/$mark films"))
            open.add(Ui.confirm(m, "Delete \"$mark\"?", "x", "Delete") { fail("answered by itself") })
            open.add(Ui.input(m, "Rename", initial = "$mark.jpg") { fail("answered by itself") })
        }
        waitFor("the windows") { open.all { it.isShowing } }
        inst.runOnMainSync { app.lock() }
        waitFor("the windows to close") { open.none { it.isShowing } }
        val g = m.findViewById<GridView>(R.id.grid)
        assertEquals(0, g.adapter.count)
        fun texts(w: android.view.View): List<String> = when (w) {
            is android.widget.TextView -> listOf(w.text.toString())
            is android.view.ViewGroup -> (0 until w.childCount).flatMap { texts(w.getChildAt(it)) }
            else -> emptyList()
        }
        inst.runOnMainSync { assertEquals(emptyList<String>(), texts(m.window.decorView).filter { it.contains(mark) }) }
    }

    /** What Android keeps of the screen when it stops: no folder name in the clear, and the folder comes back. */
    @Test fun theSavedState_holdsNoName_andBringsTheFolderBack() {
        app.settings.lockDelayMs = 60_000L
        val m = startMain()
        tap("$mark photos")
        inst.waitForIdleSync()
        val b = android.os.Bundle()
        inst.runOnMainSync { m.moveTaskToBack(true) }
        Thread.sleep(1500)
        inst.runOnMainSync { inst.callActivityOnSaveInstanceState(m, b) }
        val p = android.os.Parcel.obtain()
        p.writeBundle(b)
        val raw = p.marshall(); p.recycle()
        assertFalse(String(raw, Charsets.UTF_16LE).contains(mark) || String(raw.drop(1).toByteArray(), Charsets.UTF_16LE).contains(mark) || String(raw, Charsets.ISO_8859_1).contains(mark))
        assertEquals("$mark photos", app.settings.openDir(v.keys, b.getString("dirSealed")!!))
    }

    // ------------------------------------------------------------ copies cut off while moving out

    @Test fun aHalfWrittenCopyOutside_isRemovedAtTheNextStart_andNothingElse() {
        val base = TestTreeProvider.base(ctx).apply { deleteRecursively(); mkdirs() }
        val tree = DocumentsContract.buildTreeDocumentUri(TestTreeProvider.AUTHORITY, TestTreeProvider.ROOT_ID)
        val root = DocumentsContract.buildDocumentUriUsingTree(tree, TestTreeProvider.ROOT_ID)
        fun make(n: String): Uri = DocumentsContract.createDocument(ctx.contentResolver, root, "application/octet-stream", n)!!
        val parts = Traces.Parts(ctx, tree, app.settings.treeUri)
        val cut = Traces.newPartName(); val named = Traces.newPartName()
        val d1 = make(cut); parts.writing(d1, cut); File(base, cut).writeText("$mark half")
        // Finished and given its real name, but killed before the note went: it must stay.
        val d2 = make(named); parts.writing(d2, named); File(base, named).writeText("$mark whole")
        DocumentsContract.renameDocument(ctx.contentResolver, d2, "real.txt")
        // Tj's own file with a like name, and one a note never may name.
        val other = Traces.newPartName(); File(base, other).writeText("Tj's")
        val real = make("mine.txt"); parts.writing(real, "mine.txt"); File(base, "mine.txt").writeText("Tj's")
        Traces.removeParts(ctx)
        assertFalse("the half-written copy is gone", File(base, cut).exists())
        assertEquals("$mark whole", File(base, "real.txt").readText())
        assertEquals("Tj's", File(base, other).readText())
        assertEquals("Tj's", File(base, "mine.txt").readText())
        base.deleteRecursively()
        File(ctx.noBackupFilesDir, "parts").delete()
    }

    @Test fun movingOut_leavesNoNoteAndNoHalfCopy_whenItEndsOrIsStopped() {
        val base = TestTreeProvider.base(ctx).apply { deleteRecursively(); mkdirs() }
        val tree = DocumentsContract.buildTreeDocumentUri(TestTreeProvider.AUTHORITY, TestTreeProvider.ROOT_ID)
        val parts = Traces.Parts(ctx, tree, app.settings.treeUri)
        val job = Job("out")
        Transfers(ctx.contentResolver, v, null).export(listOf("$mark photos", "$mark data.zip"), tree, false, job, parts)
        parts.close()
        assertEquals(job.failed.toString(), 0, job.failed.size)
        assertArrayEquals(made["$mark data.zip"], File(base, "$mark data.zip").readBytes())
        assertArrayEquals(made["$mark photos/$mark 3.jpg"], File(base, "$mark photos/$mark 3.jpg").readBytes())
        assertFalse(File(ctx.noBackupFilesDir, "parts").exists())
        // Stopped in the middle (Vault locks): the vault keeps the file, the half copy goes at once.
        base.deleteRecursively(); base.mkdirs()
        val stop = Job("out")
        Thread { while (stop.doneBytes == 0L) Thread.yield(); stop.cancelled = true }.start()
        val p2 = Traces.Parts(ctx, tree, app.settings.treeUri)
        Transfers(ctx.contentResolver, v, null).export(listOf("$mark films/old/$mark clip.mp4"), tree, true, stop, p2)
        p2.close()
        assertEquals(0, base.walkTopDown().count { it.isFile })
        assertFalse(File(ctx.noBackupFilesDir, "parts").exists())
        assertArrayEquals(made["$mark films/old/$mark clip.mp4"], content(v, "$mark films/old/$mark clip.mp4"))
        base.deleteRecursively()
    }

    // ------------------------------------------------------------ default apps

    /** Catches what is started outside the app, and lets nothing through. */
    private class Catch : Instrumentation.ActivityMonitor() {
        val got = java.util.concurrent.LinkedBlockingQueue<Intent>()
        override fun onStartActivity(i: Intent): Instrumentation.ActivityResult? {
            if (i.component?.packageName == "com.tjshea.vault") return null
            got.add(i)
            return Instrumentation.ActivityResult(Activity.RESULT_OK, null)
        }
    }

    private val player = "com.tjshea.vault.test/com.tjshea.vault.TestPlayerActivity"

    @Test fun aChosenApp_opensItsKindOfFile_andTheOthersStayAsTheyWere() {
        val s = app.settings
        startMain()
        s.setOpener(DefaultApps.Group.VIDEO.name, player, "Test player")
        val c = Catch()
        inst.addMonitor(c)
        try {
            tap("$mark films"); inst.waitForIdleSync(); tap("old"); inst.waitForIdleSync(); tap("$mark clip.mp4")
            val i = c.got.poll(5, TimeUnit.SECONDS)!!
            assertEquals(player, i.component!!.flattenToString())
            assertEquals("video/mp4", i.type)
            assertFalse(Uri.decode(i.dataString).contains(mark))
            assertTrue(i.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
            assertEquals(0, i.flags and Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            assertTrue(app.externalLaunch)
            app.externalLaunch = false
            // Asked each time: Android's list.
            s.setOpener(DefaultApps.Group.VIDEO.name, "ask", null)
            tap("$mark clip.mp4")
            assertEquals(Intent.ACTION_CHOOSER, c.got.poll(5, TimeUnit.SECONDS)!!.action)
            // An app that is gone: Vault's own viewer opens it instead, and the choice is kept for when it is back.
            s.setOpener(DefaultApps.Group.VIDEO.name, "com.example.gone/com.example.gone.Player", "Gone")
            val mon = inst.addMonitor(ViewerActivity::class.java.name, null, false)
            tap("$mark clip.mp4")
            val a = inst.waitForMonitorWithTimeout(mon, 8_000)
            inst.removeMonitor(mon)
            assertNotNull("no viewer for a file whose app is gone", a)
            assertNull(c.got.poll())
            a!!.finish()
            assertEquals("com.example.gone/com.example.gone.Player", s.opener(DefaultApps.Group.VIDEO.name))
        } finally {
            inst.removeMonitor(c)
        }
    }

    /** Runs in the other app for real: it gets the right bytes under a plain name, and nothing after the lock. */
    @Test fun theOtherAppReallyReadsTheFile() {
        startMain()
        app.settings.setOpener(DefaultApps.Group.VIDEO.name, player, "Test player")
        inst.uiAutomation.executeShellCommand("logcat -c").close()
        tap("$mark films"); inst.waitForIdleSync(); tap("old"); inst.waitForIdleSync(); tap("$mark clip.mp4")
        fun log() = java.io.FileInputStream(inst.uiAutomation.executeShellCommand("logcat -d -s TestPlayer").fileDescriptor).use { String(it.readBytes()) }
        val want = sha(made["$mark films/old/$mark clip.mp4"]!!).joinToString("") { "%02x".format(it) }
        val end = System.currentTimeMillis() + 20_000
        var l = log()
        while ("sha256=" !in l && System.currentTimeMillis() < end) { Thread.sleep(300); l = log() }
        assertTrue(l, "sha256=$want" in l)
        assertTrue(l, "name=Video.mp4" in l)
        assertFalse(l, mark in l)
        assertNotNull("still open while the player plays", app.vault)
    }

    @Test fun everyKindOfFile_hasOneGroup() {
        val want = mapOf("a.mp4" to "VIDEO", "a.MKV" to "VIDEO", "a.webm" to "VIDEO", "a.avi" to "VIDEO", "a.ts" to "VIDEO", "a.mp3" to "AUDIO", "a.flac" to "AUDIO",
            "a.jpg" to "IMAGE", "a.png" to "IMAGE", "a.heic" to "IMAGE", "a.pdf" to "PDF", "a.txt" to "TEXT", "a.csv" to "TEXT", "a.json" to "TEXT",
            "a.docx" to "OFFICE", "a.xlsx" to "OFFICE", "a.ppt" to "OFFICE", "a.epub" to "BOOK", "a.cbz" to "BOOK", "a.zip" to "ARCHIVE", "a.7z" to "ARCHIVE",
            "a.apk" to "OTHER", "a.xyz" to "OTHER", "noending" to "OTHER")
        assertEquals(want, want.mapValues { DefaultApps.groupOf(it.key).name })
        assertNotEquals(DefaultApps.groupOf("a.apk"), DefaultApps.groupOf("a.zip"))
    }
}
