package com.tjshea.vault

import android.app.Activity
import android.app.UiAutomation
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.tjshea.vault.core.FileBlobStore
import com.tjshea.vault.core.RecoveryCode
import com.tjshea.vault.core.Vault
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream

/** Pictures of the main screens for review (CI pulls them as an artifact). Not a pass/fail test of looks. */
@RunWith(AndroidJUnit4::class)
class ScreenshotTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val ctx = inst.targetContext
    private val out = File(ctx.filesDir, "shots").apply { mkdirs() }

    @Volatile private var current: Activity? = null
    private val tracker = object : android.app.Application.ActivityLifecycleCallbacks {
        override fun onActivityResumed(a: Activity) { current = a }
        override fun onActivityCreated(a: Activity, b: android.os.Bundle?) {}
        override fun onActivityStarted(a: Activity) {}
        override fun onActivityPaused(a: Activity) {}
        override fun onActivityStopped(a: Activity) {}
        override fun onActivitySaveInstanceState(a: Activity, b: android.os.Bundle) {}
        override fun onActivityDestroyed(a: Activity) {}
    }

    /** The app's windows are FLAG_SECURE, so a system screenshot is blank: draw the window ourselves. */
    private fun shot(name: String) {
        Thread.sleep(1500)
        inst.waitForIdleSync()
        inst.runOnMainSync {
            val v = current?.window?.decorView ?: return@runOnMainSync
            if (v.width == 0) return@runOnMainSync
            val b = Bitmap.createBitmap(v.width, v.height, Bitmap.Config.ARGB_8888)
            v.draw(Canvas(b))
            FileOutputStream(File(out, "$name.png")).use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }
    }

    /** The dialog on top, drawn like [shot]; waits until there is one that is not [not]. */
    private fun dialogShot(name: String, not: android.app.AlertDialog? = null): android.app.AlertDialog? {
        @Suppress("UNCHECKED_CAST")
        val shown = Ui::class.java.getDeclaredField("shown").apply { isAccessible = true }.get(Ui) as Map<android.app.AlertDialog, *>
        var d: android.app.AlertDialog? = null
        val end = System.currentTimeMillis() + 10_000
        while (d == null && System.currentTimeMillis() < end) {
            Thread.sleep(300)
            inst.runOnMainSync { d = shown.keys.firstOrNull { it !== not && it.isShowing } }
        }
        android.util.Log.i("Vault", "picture $name: ${if (d == null) "no dialog, of ${shown.size}" else "ok"}")
        Thread.sleep(700)
        inst.runOnMainSync {
            val v = d?.window?.decorView ?: return@runOnMainSync
            if (v.width == 0) return@runOnMainSync
            val b = Bitmap.createBitmap(v.width, v.height, Bitmap.Config.ARGB_8888)
            v.draw(Canvas(b))
            FileOutputStream(File(out, "$name.png")).use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }
        return d
    }

    private fun picture(hue: Float): ByteArray {
        val b = Bitmap.createBitmap(640, 480, Bitmap.Config.ARGB_8888)
        val c = Canvas(b)
        c.drawColor(Color.HSVToColor(floatArrayOf(hue, 0.5f, 0.85f)))
        c.drawCircle(320f, 240f, 150f, Paint().apply { color = Color.WHITE; alpha = 160 })
        return ByteArrayOutputStream().also { b.compress(Bitmap.CompressFormat.JPEG, 85, it) }.toByteArray()
    }

    private fun <T : Activity> launch(cls: Class<T>, clear: Boolean = true, extra: Intent.() -> Unit = {}): Activity {
        val mon = inst.addMonitor(cls.name, null, false)
        val flags = Intent.FLAG_ACTIVITY_NEW_TASK or (if (clear) Intent.FLAG_ACTIVITY_CLEAR_TASK else 0)
        ctx.startActivity(Intent(ctx, cls).addFlags(flags).apply(extra))
        return inst.waitForMonitorWithTimeout(mon, 15_000)!!
    }

    @Test fun screens() {
        val app = VaultApp.app
        app.registerActivityLifecycleCallbacks(tracker)
        val dir = File(ctx.filesDir, "shot-vault").apply { deleteRecursively() }
        val code = RecoveryCode.generate()
        val v = Vault.create(FileBlobStore(dir), code)
        fun add(d: String, n: String, b: ByteArray) = v.importStream(d, n, ByteArrayInputStream(b), b.size.toLong(), System.currentTimeMillis() - n.length * 86_400_000L)
        v.mkdir("", "Movies"); v.mkdir("", "Photos"); v.mkdir("", "Documents"); v.mkdir("", "Music")
        for (i in 1..6) add("Photos", "Beach day $i.jpg", picture(i * 50f))
        add("", "Holiday 2024.jpg", picture(200f))
        add("", "Passport scan.jpg", picture(30f))
        add("", "Tax return 2025.pdf", ByteArray(240_000))
        add("", "Notes.txt", "private".toByteArray())
        add("", "Backup.zip", ByteArray(1_500_000))
        add("Movies", "Episode 2.mkv", ByteArray(3_000_000))
        add("Movies", "Episode 10.mkv", ByteArray(3_000_000))
        add("Music", "Song.mp3", ByteArray(500_000))

        // Make the app think it is set up, then open it unlocked.
        app.settings.treeUri = Uri.parse("content://com.android.externalstorage.documents/tree/primary%3Acache_data")
        app.settings.setPin("1234", Settings.Secrets(code, v.keys))
        app.settings.grid = false
        app.settings.askedAccess = true
        app.settings.setLastDir(v.keys, "")
        inst.runOnMainSync { app.unlocked(v) }
        try {
            var a = launch(MainActivity::class.java)
            shot("01-list")
            inst.runOnMainSync { app.settings.grid = true; a.recreate() }
            shot("02-grid")
            app.settings.setLastDir(v.keys, "Photos")
            a.finish()
            a = launch(MainActivity::class.java)
            shot("03-grid-photos")
            inst.uiAutomation.setRotation(UiAutomation.ROTATION_FREEZE_90)
            shot("04-grid-landscape")
            inst.uiAutomation.setRotation(UiAutomation.ROTATION_FREEZE_0)
            val pic = "Photos/Beach day 3.jpg"
            val va = launch(ViewerActivity::class.java, clear = false) {
                putExtra(ViewerActivity.EXTRA_PATH, pic); putExtra(ViewerActivity.EXTRA_SIBLINGS, arrayOf(pic))
            }
            shot("07-viewer-photo")
            va.finish()
            app.settings.grid = false
            app.settings.setLastDir(v.keys, "Documents")
            a = launch(MainActivity::class.java)
            shot("08-empty-folder")
            // The screen in front: the one [launch] saw can be the older one, made again (turned) just before it was closed.
            inst.runOnMainSync { DefaultApps.settings(current!!) }
            dialogShot("10-default-apps")?.let { d -> inst.runOnMainSync { d.listView.performItemClick(d.listView.getChildAt(0), 0, 0) } }
            val open = dialogShot("11-videos-open-with")
            open?.let { d ->
                val last = d.listView.adapter.count - 1
                inst.runOnMainSync { d.listView.performItemClick(d.listView.getChildAt(last), last, last.toLong()) }
            }
            dialogShot("12-default-apps-chosen", open)?.let { d -> inst.runOnMainSync { d.dismiss() } }
            // Encrypted folders: one locked, one open; its password; what is said before the first one; a new password.
            val pw = "four random words here".toCharArray()
            v.boxes.create("", "Finances", pw, pw).let { b -> v.importStream("Finances", "x", ByteArrayInputStream(ByteArray(9)), 9, 0); v.boxes.close(b) }
            v.boxes.create("", "Medical", pw, pw).let { for (i in 1..3) add("Medical", "Letter $i.pdf", ByteArray(90_000)) }
            app.settings.setLastDir(v.keys, "")
            inst.runOnMainSync { current!!.finish() }
            a = launch(MainActivity::class.java)
            shot("13-encrypted-folders")
            inst.runOnMainSync { app.settings.grid = true; a.recreate() }
            shot("14-encrypted-folders-grid")
            app.settings.grid = false
            inst.runOnMainSync { (current as MainActivity).encrypted.open(v.boxes.at("Finances")!!) {} }
            dialogShot("15-password")?.let { d -> inst.runOnMainSync { d.dismiss() } }
            inst.runOnMainSync { (current as MainActivity).encrypted.encrypt(v.entry("Photos")!!) }
            val told = dialogShot("16-before-the-first")
            told?.let { d -> inst.runOnMainSync { d.getButton(android.app.AlertDialog.BUTTON_POSITIVE).performClick() } }
            dialogShot("17-new-password", told)?.let { d -> inst.runOnMainSync { d.dismiss() } }
            // Vault's own picker for files and whole folders (with storage access, as after Tj allows it).
            for (p in listOf(android.Manifest.permission.READ_EXTERNAL_STORAGE, android.Manifest.permission.WRITE_EXTERNAL_STORAGE)) {
                runCatching { inst.uiAutomation.grantRuntimePermission(ctx.packageName, p) }
            }
            val ext = android.os.Environment.getExternalStorageDirectory()
            File(ext, "Download/Summer trip/Day 1").mkdirs()
            File(ext, "Download/Summer trip/beach.jpg").writeBytes(picture(120f))
            File(ext, "Download/Private notes.txt").writeText("x")
            val pick = launch(ImportActivity::class.java, clear = false) { putExtra(ImportActivity.EXTRA_DEST, "Vault") }
            shot("09-add-picker")
            pick.finish()
            File(ext, "Download/Summer trip").deleteRecursively()
            File(ext, "Download/Private notes.txt").delete()
            inst.runOnMainSync { app.lock() }
            shot("05-lock")
            a.finish()
            app.settings.grid = false
            val s = launch(SetupActivity::class.java)
            shot("06-setup-welcome")
            s.finish()
        } finally {
            app.unregisterActivityLifecycleCallbacks(tracker)
            inst.uiAutomation.setRotation(UiAutomation.ROTATION_UNFREEZE)
            inst.runOnMainSync { app.lock() }
            app.settings.clearCache()
            ctx.getSharedPreferences("vault", 0).edit().clear().commit()
            dir.deleteRecursively()
        }
    }
}
