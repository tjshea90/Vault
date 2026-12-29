package com.tjshea.vault

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.net.Uri
import android.provider.DocumentsContract
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.EditText
import android.widget.GridView
import android.widget.TextView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.tjshea.vault.core.Box
import com.tjshea.vault.core.BoxFile
import com.tjshea.vault.core.Boxes
import com.tjshea.vault.core.Entry
import com.tjshea.vault.core.FileBlobStore
import com.tjshea.vault.core.Gcm
import com.tjshea.vault.core.RecoveryCode
import com.tjshea.vault.core.Vault
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
import java.io.InputStream
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlin.random.Random

/**
 * Encrypted folders (1.3.0) on a device: the screens, what other apps get, what stays behind when one is locked, moving in
 * and out, and how fast it is. The storage itself is tested on the JVM (core/Box*Test).
 */
@RunWith(AndroidJUnit4::class)
class EncryptedFoldersTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val ctx = inst.targetContext
    private val app get() = VaultApp.app
    private val dir = File(ctx.filesDir, "box-vault")
    private val code = RecoveryCode.generate()
    private lateinit var v: Vault
    private var main: MainActivity? = null
    @get:org.junit.Rule val timeout: org.junit.rules.Timeout = org.junit.rules.Timeout.seconds(200)

    /** In the names and contents of what is in the encrypted folder, and nowhere else. */
    private val mark = "zebrasecret"
    private val pw = "horse battery staple"
    private val made = LinkedHashMap<String, List<Byte>>()

    private fun c(s: String) = s.toCharArray()
    private fun jpeg(hue: Float): ByteArray {
        val b = Bitmap.createBitmap(900, 700, Bitmap.Config.ARGB_8888)
        Canvas(b).drawColor(Color.HSVToColor(floatArrayOf(hue, 0.6f, 0.9f)))
        return ByteArrayOutputStream().also { b.compress(Bitmap.CompressFormat.JPEG, 90, it) }.toByteArray()
    }
    private fun sha(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).toList()
    private class Sum : java.io.OutputStream() {
        val d: MessageDigest = MessageDigest.getInstance("SHA-256")
        override fun write(b: Int) = d.update(b.toByte())
        override fun write(b: ByteArray, off: Int, len: Int) = d.update(b, off, len)
    }
    private fun sum(i: InputStream): List<Byte> = Sum().also { o -> i.use { it.copyTo(o) } }.d.digest().toList()
    private fun content(vault: Vault, path: String): List<Byte> = Sum().also { vault.exportTo(vault.entry(path) ?: error("no $path"), it) }.d.digest().toList()

    @Before fun setUp() {
        dir.deleteRecursively()
        ctx.cacheDir.listFiles()?.forEach { it.deleteRecursively() }
        v = Vault.create(FileBlobStore(dir), code)
        fun add(d: String, n: String, b: ByteArray) { v.importStream(d, n, ByteArrayInputStream(b), b.size.toLong(), 1_600_000_000_000 + n.length); made[if (d.isEmpty()) n else "$d/$n"] = sha(b) }
        for (i in 1..12) add("Private", "$mark $i.jpg", jpeg(i * 25f) + "$mark $i".toByteArray())
        add("Private/$mark deep", "$mark notes.txt", "$mark hello".repeat(50).toByteArray())
        add("Private/$mark deep", "$mark clip.mp4", Random(1).nextBytes(2_200_000))
        add("", "plain notes.txt", "nothing special".repeat(50).toByteArray())
        add("Open things", "picture.jpg", jpeg(300f))
        app.settings.treeUri = Uri.parse("content://com.android.externalstorage.documents/tree/primary%3Aboxes")
        app.settings.askedAccess = true
        app.settings.setPin("1234", Settings.Secrets(code, v.keys))
        app.settings.grid = false
        app.settings.lockDelayMs = 60_000L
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

    private fun settle() {
        inst.waitForIdleSync()
        app.io.submit {}.get(30, TimeUnit.SECONDS)
        app.jobs.submit {}.get(60, TimeUnit.SECONDS)
        inst.waitForIdleSync()
    }

    private fun waitFor(what: String, secs: Int = 30, ok: () -> Boolean) {
        val end = System.currentTimeMillis() + secs * 1000L
        while (System.currentTimeMillis() < end) {
            var r = false
            inst.runOnMainSync { r = ok() }
            if (r) return
            Thread.sleep(50)
        }
        throw AssertionError("timed out waiting for: $what; windows: ${dialogs().map { d -> texts(d.window!!.decorView) }}")
    }

    private fun startMain(): MainActivity {
        val mon = inst.addMonitor(MainActivity::class.java.name, null, false)
        ctx.startActivity(Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
        val a = inst.waitForMonitorWithTimeout(mon, 15_000) as MainActivity
        inst.removeMonitor(mon)
        waitFor("the main screen") { a.hasWindowFocus() }
        main = a
        return a
    }

    private fun texts(w: View): List<String> = when (w) {
        is TextView -> listOf(w.text.toString())
        is ViewGroup -> (0 until w.childCount).flatMap { texts(w.getChildAt(it)) }
        else -> emptyList()
    }
    private fun views(w: View): List<View> = listOf(w) + if (w is ViewGroup) (0 until w.childCount).flatMap { views(w.getChildAt(it)) } else emptyList()

    @Suppress("UNCHECKED_CAST")
    private fun dialogs(): List<AlertDialog> {
        val shown = Ui::class.java.getDeclaredField("shown").apply { isAccessible = true }.get(Ui) as Map<AlertDialog, *>
        return shown.keys.filter { it.isShowing }
    }
    private fun dialog(says: String): AlertDialog {
        var d: AlertDialog? = null
        waitFor("a window that says \"$says\"") { d = dialogs().firstOrNull { w -> texts(w.window!!.decorView).any { says in it } }; d != null }
        return d!!
    }
    private fun type(d: AlertDialog, vararg s: String) = inst.runOnMainSync {
        val f = views(d.window!!.decorView).filterIsInstance<EditText>()
        assertEquals(s.size, f.size)
        for ((e, t) in f.zip(s)) e.setText(t)
    }
    private fun press(d: AlertDialog, which: Int = AlertDialog.BUTTON_POSITIVE) = inst.runOnMainSync { d.getButton(which).performClick() }
    private fun gone(d: AlertDialog) = waitFor("the window to go", 60) { !d.isShowing }

    private fun rows(): List<String> {
        var r = emptyList<String>()
        inst.runOnMainSync {
            val g = main!!.findViewById<GridView>(R.id.grid)
            r = (0 until g.adapter.count).map { i -> val w = g.adapter.getView(i, null, g); w.findViewById<TextView>(R.id.name).text.toString() + " | " + w.findViewById<TextView>(R.id.info).text }
        }
        return r
    }
    private fun tap(name: String) = inst.runOnMainSync {
        val g = main!!.findViewById<GridView>(R.id.grid)
        val pos = (0 until g.adapter.count).first { (g.adapter.getItem(it) as Entry).name == name }
        g.performItemClick(null, pos, pos.toLong())
    }

    /** "Private" as an encrypted folder, made without the screens. */
    private fun encrypt(): Box {
        val b = v.boxes.convert("Private", c(pw), c(pw))
        val r = v.boxes.encryptRest(b)
        assertTrue("${r.failed}", r.finished)
        return b
    }

    // ------------------------------------------------------------ the screens

    @Test fun fromAFolder_toAnEncryptedOne_andBack_onTheScreen() {
        val m = startMain()
        val e = v.entry("Private")!!
        inst.runOnMainSync { m.encrypted.encrypt(e) }
        val told = dialog("has a password of its own")
        assertTrue(texts(told.window!!.decorView).any { "Nobody can reset it" in it && "can be guessed" in it })
        press(told)
        var d = dialog("If you forget this password")
        assertTrue(d.window!!.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0)
        // What is not good enough, or not the same, goes nowhere.
        for ((a, b, say) in listOf(Triple("short", "short", "at least 8"), Triple("123456789", "123456789", "Only digits"), Triple(pw, "$pw!", "not the same"))) {
            type(d, a, b); press(d); dialog(say)
            assertTrue(v.boxes.list().isEmpty())
        }
        type(d, pw, pw); press(d); gone(d)
        settle()
        waitFor("the work to end", 60) { v.boxes.list().singleOrNull()?.let { v.boxes.ready(it) } == true }
        val box = v.boxes.list().single()
        assertEquals("Private | Encrypted, open · 13 items", rows().single { it.startsWith("Private") })
        for ((p, s) in made) assertEquals(p, s, content(v, p))
        // Locked from the menu.
        inst.runOnMainSync { m.encrypted.lock(box) }
        assertEquals("Private | Encrypted, locked", rows().single { it.startsWith("Private") })
        // A tap asks for the password; a wrong one says so and the window stays.
        tap("Private"); tap("Private"); d = dialog("\"Private\" is encrypted")
        assertEquals("tapped twice: one window", 1, dialogs().size)
        type(d, "not the password"); press(d); dialog("That is not its password")
        assertFalse(box.isOpen)
        inst.runOnMainSync { assertEquals("a wrong password is typed anew, not added to", 0, views(d.window!!.decorView).filterIsInstance<EditText>().single().length()) }
        type(d, pw); press(d); gone(d)
        waitFor("the folder's list") { (m.findViewById<GridView>(R.id.grid).adapter.count) == 13 }
        assertTrue(rows().any { it.startsWith("$mark 1.jpg") })
        // Locked while Tj is in it: out of it, and nothing of it on the screen.
        inst.runOnMainSync { m.encrypted.lock(box) }
        inst.waitForIdleSync()
        inst.runOnMainSync { assertEquals(emptyList<String>(), texts(m.window.decorView).filter { mark in it }) }
        assertTrue(rows().any { it.startsWith("plain notes.txt") })
        // Another password, then no encryption at all.
        inst.runOnMainSync { m.encrypted.changePassword(box) }
        d = dialog("New password for"); type(d, "wrong one", "another password", "another password"); press(d); dialog("That is not the present password")
        type(d, pw, "another password", "another password"); press(d); gone(d)
        assertFalse(v.boxes.open(box, c(pw)))
        inst.runOnMainSync { m.encrypted.turnOff(box) }
        d = dialog("\"Private\" is encrypted"); type(d, "another password"); press(d); gone(d)
        press(dialog("Turn off encryption?"))
        waitFor("the work to end", 60) { v.boxes.list().isEmpty() }
        settle()
        assertEquals("Private | 13 items", rows().single { it.startsWith("Private") })
        for ((p, s) in made) { assertEquals(p, s, content(v, p)); assertEquals(3, v.entry(p)!!.fmt) }
    }

    @Test fun aNewOne_fromThePlusMenu() {
        val m = startMain()
        app.settings.toldAboutEncryption = true
        inst.runOnMainSync { m.encrypted.create("Open things") }
        var d = dialog("New encrypted folder"); type(d, "Papers"); press(d)
        d = dialog("Password for \"Papers\""); type(d, pw, pw); press(d); gone(d)
        assertTrue(v.boxes.at("Open things/Papers")!!.isOpen)
        // Cancelled: nothing is made.
        inst.runOnMainSync { m.encrypted.create("") }
        d = dialog("New encrypted folder"); type(d, "Never"); press(d)
        d = dialog("Password for \"Never\""); type(d, pw, pw); press(d, AlertDialog.BUTTON_NEGATIVE); gone(d)
        app.slow.submit {}.get(60, TimeUnit.SECONDS)
        assertNull(v.entry("Never")); assertEquals(1, v.boxes.list().size)
    }

    /** Encrypting was cut off: opening the folder goes on with it. Turning off was: Tj is asked. */
    @Test fun unfinishedWork_isTakenUpWhenTheFolderIsOpened() {
        val b = v.boxes.convert("Private", c(pw), c(pw))
        var n = 0
        assertTrue(v.boxes.encryptRest(b, com.tjshea.vault.core.BoxWork({ n++ }, {}, { n > 4 })).cancelled)
        v.boxes.close(b)
        val m = startMain()
        assertTrue(rows().toString(), rows().any { it.startsWith("Private | Not finished: ") && it.endsWith("locked") })
        assertTrue("names of what is not encrypted yet are hidden too", v.descendants("").none { mark in it.path })
        tap("Private"); val d = dialog("\"Private\" is encrypted"); type(d, pw); press(d); gone(d)
        waitFor("the rest", 60) { v.boxes.ready(b) }
        settle()
        n = 0
        assertTrue(v.boxes.turnOff(b, com.tjshea.vault.core.BoxWork({ n++ }, {}, { n > 6 })).cancelled)
        inst.runOnMainSync { m.encrypted.lock(b) }
        tap("Private"); dialog("\"Private\" is encrypted").let { type(it, pw); press(it); gone(it) }
        press(dialog("Turning encryption off was not finished")) // keep it encrypted
        waitFor("all of it encrypted", 60) { v.boxes.ready(b) }
        for ((p, s) in made) assertEquals(p, s, content(v, p))
    }

    // ------------------------------------------------------------ what is left when it is locked

    /** Every file of the app outside the test vault, as 8 and 16 bit text; and the sealed list of names, opened with the vault's key. */
    private fun traces(): List<String> {
        val hits = ctx.dataDir.walkTopDown().filter { it.isFile }.filter { f ->
            mark in f.path || runCatching { val b = f.readBytes(); mark in String(b, Charsets.ISO_8859_1) || mark in String(b, Charsets.UTF_16LE) || mark in String(b.drop(1).toByteArray(), Charsets.UTF_16LE) }.getOrDefault(false)
        }.map { it.relativeTo(ctx.dataDir).path }.toMutableList()
        app.settings.readCache()?.let { if (mark in String(Gcm.openPacked(v.keys.enc, it))) hits.add("the sealed list of names") }
        if (mark in app.settings.lastDir(v.keys)) hits.add("the last folder")
        return hits
    }

    @Test fun locked_nothingOfItIsLeft_inTheAppOrItsStorage() {
        val b = encrypt()
        settle(); Thread.sleep(2000); settle() // the list of names is saved a moment after a change
        val m = startMain()
        tap("Private"); inst.waitForIdleSync()
        val pictures = v.descendants("Private").filter { Thumbs.canHave(it) && it.name.endsWith(".jpg") }
        for (e in pictures) assertNotNull(Thumbs.get(v, e))
        tap("$mark deep"); inst.waitForIdleSync()
        // What Android would keep of this screen.
        val s = android.os.Bundle()
        inst.runOnMainSync { m.moveTaskToBack(true) }
        Thread.sleep(1200)
        inst.runOnMainSync { inst.callActivityOnSaveInstanceState(m, s) }
        val p = android.os.Parcel.obtain(); p.writeBundle(s); val raw = p.marshall(); p.recycle()
        assertFalse(mark in String(raw, Charsets.UTF_16LE) || mark in String(raw.drop(1).toByteArray(), Charsets.UTF_16LE) || mark in String(raw, Charsets.ISO_8859_1))
        assertEquals("", app.settings.openDir(v.keys, s.getString("dirSealed")!!))
        assertEquals("open, but nothing of it on the disk", emptyList<String>(), traces())
        inst.runOnMainSync { app.lockBox(v, b) }
        for (e in pictures) { assertNull("a picture stayed", Thumbs.cached(e)); assertNull(Thumbs.get(v, e)); assertNull(Thumbs.cached(e)) }
        inst.runOnMainSync { app.lock() }
        settle()
        assertEquals("after the lock", emptyList<String>(), traces())
        // With the PIN alone: the folder, and nothing in it.
        val nv = Vault.openWithKeys(FileBlobStore(dir), app.settings.openWithPin("1234")!!.keys, app.settings.readCache())
        assertTrue(nv.descendants("").none { mark in it.path }); assertTrue(nv.search(mark).isEmpty())
        val nb = nv.boxes.at("Private")!!
        assertEquals(14, nv.boxes.stored(nb).first)
    }

    @Test fun lockingTheVault_locksItToo() {
        val b = encrypt()
        inst.runOnMainSync { app.lock() }
        assertFalse(b.isOpen)
        try { v.boxes.open(b, c(pw)); fail("opened after the lock") } catch (_: com.tjshea.vault.core.CancelledException) {}
        assertFalse(b.isOpen)
    }

    /** Vault locks in the middle of encrypting: the work ends, and everything is there afterwards. */
    @Test fun lockedWhileEncrypting_nothingIsLost() {
        val m = startMain()
        val b = v.boxes.convert("Private", c(pw), c(pw))
        inst.runOnMainSync { m.encrypted.goOn(b) }
        Thread.sleep(150)
        inst.runOnMainSync { app.lock() }
        settle()
        val nv = Vault.openWithCode(FileBlobStore(dir), code)
        val nb = nv.boxes.at("Private")!!
        assertTrue(nv.boxes.open(nb, c(pw)))
        for ((p, s) in made) assertEquals(p, s, content(nv, p))
        assertTrue(nv.boxes.encryptRest(nb).finished)
        for ((p, s) in made) assertEquals(p, s, content(nv, p))
    }

    // ------------------------------------------------------------ other apps

    @Test fun otherApps_neverSeeIt_andLoseAFileAtTheLock() {
        val b = encrypt()
        val r = ctx.contentResolver
        fun names(u: Uri) = r.query(u, arrayOf("_display_name", "flags"), null, null, null)!!.use { q -> generateSequence { if (q.moveToNext()) q.getString(0) else null }.toList() }
        val a = VaultProvider.AUTHORITY
        // As Android's Files app asks since Android 10.
        fun found(q: String) = r.query(DocumentsContract.buildSearchDocumentsUri(a, "vault", q), arrayOf("_display_name"), android.os.Bundle().apply { putString(DocumentsContract.QUERY_ARG_DISPLAY_NAME, q) }, null)!!
            .use { c -> generateSequence { if (c.moveToNext()) c.getString(0) else null }.toList() }
        for (open in listOf(true, false)) {
            if (!open) v.boxes.close(b)
            assertEquals(listOf("Open things", "plain notes.txt"), names(DocumentsContract.buildChildDocumentsUri(a, "d:")))
            assertEquals(listOf("plain notes.txt"), found("notes"))
            assertEquals(emptyList<String>(), found(mark) + found("Private"))
            for (p in listOf("Private", "Private/$mark 1.jpg", "Private/$mark deep")) {
                assertTrue(p, runCatching { r.query(VaultProvider.uriOf(p), null, null, null, null)!!.use { it.count } }.getOrDefault(0) == 0)
                assertTrue(p, runCatching { r.openFileDescriptor(VaultProvider.uriOf(p), "r")!!.close() }.isFailure)
                assertTrue(p, runCatching { r.openFileDescriptor(VaultProvider.uriOf(p), "wt")!!.close() }.isFailure)
                assertFalse(p, runCatching { DocumentsContract.deleteDocument(r, VaultProvider.uriOf(p)) }.getOrDefault(false))
                assertNull(p, runCatching { DocumentsContract.renameDocument(r, VaultProvider.uriOf(p), "x") }.getOrNull())
                assertNull(p, runCatching { DocumentsContract.createDocument(r, VaultProvider.uriOf(p), "text/plain", "x.txt") }.getOrNull())
            }
        }
        assertTrue(v.boxes.open(b, c(pw)))
        // A file handed to another app: plain name, address made with the folder's own key, dead at the lock.
        val path = "Private/$mark deep/$mark clip.mp4"
        val u = VaultProvider.addressFor(v, v.entry(path)!!)
        assertFalse(mark in Uri.decode(u.toString()))
        assertEquals(u, VaultProvider.addressFor(v, v.entry(path)!!))
        assertTrue(names(u).single().startsWith("Video "))
        assertEquals(made[path], sum(r.openInputStream(u)!!))
        val pfd = r.openFileDescriptor(u, "r")!!
        val buf = ByteArray(1000)
        assertEquals(1000, android.system.Os.pread(pfd.fileDescriptor, buf, 0, 1000, 1_500_000))
        assertEquals(1, VaultProvider.openReads())
        inst.runOnMainSync { app.lockBox(v, b) }
        assertEquals("a reader of a locked folder does not keep Vault open", 0, VaultProvider.openReads())
        try { android.system.Os.pread(pfd.fileDescriptor, buf, 0, 1000, 200_000); fail("still readable after the lock") } catch (_: android.system.ErrnoException) {}
        pfd.close()
        assertTrue(runCatching { r.openFileDescriptor(u, "r")!!.close() }.isFailure)
        assertNotNull("the vault itself is still open", app.vault)
        // A folder that holds it can't be deleted from outside.
        v.move(listOf("Private"), "Open things")
        assertFalse(runCatching { DocumentsContract.deleteDocument(r, VaultProvider.uriOf("Open things")) }.getOrDefault(false))
        r.query(VaultProvider.uriOf("Open things"), arrayOf("flags"), null, null, null)!!.use { q -> q.moveToFirst(); assertEquals(DocumentsContract.Document.FLAG_DIR_SUPPORTS_CREATE, q.getInt(0)) }
        assertNotNull(v.boxes.at("Open things/Private"))
    }

    /** Android keeps what it is asked to open: of a file in the folder it gets a number. Every kind of viewer shows it. */
    @Test fun theViewer_getsNoNameThroughAndroid() {
        encrypt()
        val m = startMain()
        tap("Private"); inst.waitForIdleSync()
        val mon = inst.addMonitor(ViewerActivity::class.java.name, null, false)
        tap("$mark 3.jpg")
        val a = inst.waitForMonitorWithTimeout(mon, 10_000)!!
        inst.removeMonitor(mon)
        val x = a.intent.extras!!
        for (k in x.keySet()) { @Suppress("DEPRECATION") val o = x.get(k); assertFalse("$k: $o", mark in "$o") }
        // A picture that is not in it, opened from a search that found files in it too.
        val y = ViewerActivity.intent(ctx, "Open things/picture.jpg", listOf("Open things/picture.jpg", "Private/$mark 3.jpg")).extras!!
        for (k in y.keySet()) { @Suppress("DEPRECATION") val o = y.get(k); assertFalse(k, mark in if (o is Array<*>) o.joinToString() else "$o") }
        assertTrue(ViewerActivity.intent(ctx, "Open things/picture.jpg", listOf("Open things/picture.jpg")).extras!!.keySet().size > 1)
        waitFor("the title") { texts(a.window.decorView).any { "$mark 3.jpg" in it } }
        val s = android.os.Bundle()
        inst.runOnMainSync { inst.callActivityOnSaveInstanceState(a, s) }
        val p = android.os.Parcel.obtain(); p.writeBundle(s); val raw = p.marshall(); p.recycle()
        assertFalse(mark in String(raw, Charsets.UTF_16LE) || mark in String(raw.drop(1).toByteArray(), Charsets.UTF_16LE))
        waitFor("the picture") { views(a.window.decorView).any { it is ZoomImageView && it.drawable != null } }
        inst.runOnMainSync { app.lock() }
        waitFor("the viewer to close") { a.isDestroyed || a.isFinishing }
        assertEquals(m, main)
    }

    // ------------------------------------------------------------ in and out

    private fun access(): Boolean {
        for (p in listOf(android.Manifest.permission.READ_EXTERNAL_STORAGE, android.Manifest.permission.WRITE_EXTERNAL_STORAGE)) runCatching { inst.uiAutomation.grantRuntimePermission(ctx.packageName, p) }
        return Stores.hasFileAccess(ctx)
    }

    @Test fun movedInFromTheTablet_andOutAgain() {
        org.junit.Assume.assumeTrue(access())
        val b = encrypt()
        val ext = android.os.Environment.getExternalStorageDirectory()
        val src = File(ext, "Download/box-src").apply { deleteRecursively(); mkdirs() }
        File(src, "Sub").mkdirs()
        val one = Random(5).nextBytes(400_000); val two = Random(6).nextBytes(70)
        fun put(n: String, x: ByteArray) = File(src, n).apply { writeBytes(x); setLastModified(1_650_000_000_000) }
        put("a.bin", one); put("Sub/b.bin", two)
        var job = Job("in")
        Transfers(ctx.contentResolver, v, app.settings.treeUri, true).importPaths(listOf(src), "Private/$mark deep", true, job)
        assertEquals("${job.failed}", 0, job.failed.size); assertEquals(emptyList<String>(), job.kept); assertEquals(2, job.doneItems)
        assertFalse("the originals are gone", src.exists())
        assertEquals(sha(one), content(v, "Private/$mark deep/box-src/a.bin")); assertEquals(sha(two), content(v, "Private/$mark deep/box-src/Sub/b.bin"))
        assertEquals(4, v.entry("Private/$mark deep/box-src/a.bin")!!.fmt)
        // Into a locked one: refused, and the original stays.
        src.mkdirs(); put("c.bin", two)
        v.boxes.close(b)
        job = Job("in")
        Transfers(ctx.contentResolver, v, app.settings.treeUri, true).importPaths(listOf(File(src, "c.bin")), "Private", true, job)
        assertEquals(1, job.failed.size); assertEquals(sha(two), sha(File(src, "c.bin").readBytes()))
        // Out: a locked one is left alone; an open one comes out whole, and the emptied folder goes.
        val base = TestTreeProvider.base(ctx).apply { deleteRecursively(); mkdirs() }
        val tree = DocumentsContract.buildTreeDocumentUri(TestTreeProvider.AUTHORITY, TestTreeProvider.ROOT_ID)
        job = Job("out")
        Transfers(ctx.contentResolver, v, null).export(listOf("Private", "plain notes.txt"), tree, true, job)
        assertEquals(1, job.failed.size); assertTrue(job.failed[0], "locked" in job.failed[0])
        assertFalse(File(base, "Private").exists()); assertTrue(File(base, "plain notes.txt").isFile)
        assertNotNull(v.boxes.at("Private"))
        assertTrue(v.boxes.open(b, c(pw)))
        job = Job("out")
        Transfers(ctx.contentResolver, v, null).export(listOf("Private"), tree, true, job)
        assertEquals("${job.failed}", 0, job.failed.size)
        for ((p, s) in made) if (p.startsWith("Private/")) assertEquals(p, s, sum(File(base, p).inputStream()))
        assertNull(v.entry("Private")); assertTrue(v.boxes.list().isEmpty())
        base.deleteRecursively(); src.deleteRecursively()
    }

    /** Picked for a folder that was locked meanwhile: its password is asked, and nothing lands in a normal folder. */
    @Test fun whatWasPickedForALockedFolder_waitsForItsPassword() {
        org.junit.Assume.assumeTrue(access())
        val b = encrypt()
        val f = File(android.os.Environment.getExternalStorageDirectory(), "Download/box-pick.bin").apply { writeBytes(Random(8).nextBytes(5000)); setLastModified(1_650_000_000_000) }
        val m = startMain()
        fun set(n: String, x: Any?) = MainActivity::class.java.getDeclaredField(n).apply { isAccessible = true }.set(m, x)
        val back = MainActivity::class.java.getDeclaredMethod("onActivityResult", Int::class.java, Int::class.java, Intent::class.java).apply { isAccessible = true }
        for (again in listOf(false, true)) {
            v.boxes.close(b)
            // The path is only known while the app lives; the folder's number survives in what Android saves.
            inst.runOnMainSync { set("importBox", b.id); set("importDir", if (again) null else "Private/$mark deep") }
            inst.runOnMainSync { back.invoke(m, 14, Activity.RESULT_OK, Intent().putStringArrayListExtra(ImportActivity.EXTRA_PATHS, arrayListOf(f.path)).putExtra(ImportActivity.EXTRA_MOVE, false)) }
            val d = dialog("What you picked goes into this folder.")
            if (again) { press(d, AlertDialog.BUTTON_NEGATIVE); gone(d); settle(); break }
            // The keyboard's "Done", pressed twice: it is still added once.
            type(d, pw)
            inst.runOnMainSync { views(d.window!!.decorView).filterIsInstance<EditText>().single().run { repeat(2) { onEditorAction(android.view.inputmethod.EditorInfo.IME_ACTION_DONE) } } }
            gone(d); settle()
            waitFor("the file") { v.entry("Private/$mark deep/box-pick.bin") != null }
        }
        assertEquals("nowhere else", 1, v.also { it.boxes.open(b, c(pw)) }.descendants("").count { it.name == "box-pick.bin" })
        // An encrypted folder that is open does not get in the way of adding anywhere else: the normal way, at once.
        inst.runOnMainSync { set("importBox", null); set("importDir", null); back.invoke(m, 14, Activity.RESULT_OK, Intent().putStringArrayListExtra(ImportActivity.EXTRA_PATHS, arrayListOf(f.path)).putExtra(ImportActivity.EXTRA_MOVE, false)) }
        settle()
        waitFor("the file beside it") { v.entry("box-pick.bin") != null }
        assertEquals(3, v.entry("box-pick.bin")!!.fmt)
        assertTrue(f.isFile); f.delete()
    }

    // ------------------------------------------------------------ how fast

    /** On this device, with the real password step. The numbers are in the log ("SPEED"), for the report; only gross faults fail here. */
    @Test fun howFastItIs() {
        fun ms(f: () -> Unit): Double { val t = System.nanoTime(); f(); return (System.nanoTime() - t) / 1e6 }
        fun say(s: String) { Log.i("Vault", "SPEED $s") }
        v.boxes.create("", "Warm", c(pw), c(pw))
        lateinit var b: Box
        say("make a folder (the password step twice): %.0f ms".format(ms { b = v.boxes.create("", "Fast", c(pw), c(pw)) }))
        val rt = Runtime.getRuntime()
        v.boxes.close(b)
        say("open it (once): ${List(3) { v.boxes.close(b); "%.0f".format(ms { assertTrue(v.boxes.open(b, c(pw))) }) }} ms; memory limit ${rt.maxMemory() shr 20} MB, in use ${(rt.totalMemory() - rt.freeMemory()) shr 20} MB")
        say("opening content in memory: %.0f MB/s; the light way: %.0f MB/s".format(Boxes.speed(), Vault.scrambleSpeed()))
        val big = Random(3).nextBytes(1 shl 20)
        class Many(val n: Int) : InputStream() {
            var p = 0L
            override fun read() = throw UnsupportedOperationException()
            override fun read(x: ByteArray, off: Int, len: Int): Int { if (p >= n.toLong() shl 20) return -1; val at = (p and 0xfffff).toInt(); val k = minOf(len, (1 shl 20) - at); System.arraycopy(big, at, x, off, k); p += k; return k }
        }
        val mb = 64
        for (round in 1..2) for ((where, what) in listOf("Fast" to "encrypted", "Open things" to "normal")) {
            lateinit var e: Entry
            val w = ms { e = v.importStream(where, "big $round.bin", Many(mb), mb.toLong() shl 20, 0) }
            val rd = ms { v.exportTo(e, object : java.io.OutputStream() { override fun write(x: Int) {}; override fun write(x: ByteArray, o: Int, l: Int) {} }) }
            val one = ByteArray(4096); val rnd = Random(4)
            val seek = v.reader(e).use { r -> ms { repeat(200) { r.read(rnd.nextLong(e.size - 4096), one, 0, 4096) } } / 200 }
            say("$what, round $round: in and checked %.0f MB/s, out %.0f MB/s, a jump in the file %.2f ms".format(mb / (w / 1000), mb / (rd / 1000), seek))
            assertTrue("$what: a jump takes $seek ms", seek < 60)
            v.delete(listOf(e.path))
        }
        for (i in 0 until 300) v.importStream("Fast/F${i % 10}", "small $i.txt", ByteArrayInputStream(ByteArray(i)), i.toLong(), 0)
        v.boxes.close(b)
        say("open it with 310 files and folders: %.0f ms".format(ms { assertTrue(v.boxes.open(b, c(pw))) }))
        assertEquals(300, v.descendants("Fast").count { !it.isDir })
        assertEquals(BoxFile.HEAD + 16L, BoxFile.storedLength(0))
    }
}
