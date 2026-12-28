package com.tjshea.vault

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.WindowManager

/**
 * "Move to Vault" in other apps' Share menus (File Manager+, the gallery, a browser download...). Copies the
 * shared files into the vault's top folder, checks each copy, then removes the original when the sending app
 * allows it. Many apps share a copy that cannot be removed: then Vault says so, so Tj can delete it there.
 */
class ShareActivity : Activity() {
    private val app get() = VaultApp.app
    private var uris: List<Uri> = emptyList()
    private var result: android.app.AlertDialog? = null
    private var lockListener: (() -> Unit)? = null

    override fun onDestroy() {
        lockListener?.let { app.removeLockListener(it) }
        super.onDestroy()
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        uris = sharedUris(intent)
        if (uris.isEmpty()) { toast("Nothing to move"); finish(); return }
        if (!app.isSetUp()) { toast("Open Vault once to set it up first"); finish(); return }
        if (app.vault != null) start() else askPin()
    }

    private fun sharedUris(i: Intent): List<Uri> {
        val out = ArrayList<Uri>()
        if (i.action == Intent.ACTION_SEND_MULTIPLE) {
            val list = if (Build.VERSION.SDK_INT >= 33) i.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
            else @Suppress("DEPRECATION") i.getParcelableArrayListExtra(Intent.EXTRA_STREAM)
            list?.let { out.addAll(it) }
        } else {
            val one = if (Build.VERSION.SDK_INT >= 33) i.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
            else @Suppress("DEPRECATION") i.getParcelableExtra(Intent.EXTRA_STREAM)
            one?.let { out.add(it) }
        }
        if (out.isEmpty()) i.clipData?.let { c -> for (k in 0 until c.itemCount) c.getItemAt(k).uri?.let { out.add(it) } }
        return out
    }

    private fun askPin() {
        setContentView(R.layout.pin_view)
        val root = findViewById<android.view.View>(android.R.id.content)
        lateinit var pad: PinPad
        pad = PinPad(root) { pin ->
            pad.busy = true
            pad.msg.text = "Opening…"
            Unlock.withPin(pin) { err ->
                pad.busy = false
                pad.clear()
                if (err == null) start() else { pad.msg.text = err; pad.shake() }
            }
        }
        pad.title.text = "Enter your PIN to move ${if (uris.size == 1) "1 file" else "${uris.size} files"} into Vault"
        pad.forgot.visibility = android.view.View.GONE
    }

    private fun start() {
        val v = app.vault ?: return
        setContentView(android.view.View(this))
        val job = Job("Moving into Vault")
        val p = Ui.Progress(this, "Moving into Vault") { job.cancelled = true }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val tick = object : Runnable {
            override fun run() {
                if (!p.dialog.isShowing) return
                p.text.text = job.current.ifEmpty { "Getting ready…" }
                if (job.totalItems > 0) p.sub.text = "${minOf(job.doneItems + 1, job.totalItems)} of ${job.totalItems}"
                if (job.totalBytes > 0) { p.bar.isIndeterminate = false; p.bar.progress = (job.doneBytes * 1000 / job.totalBytes).toInt().coerceIn(0, 1000) }
                app.main.postDelayed(this, 250)
            }
        }
        app.main.post(tick)
        // Vault locks (Tj left, or the screen went off): the names go from the screen, and the move is stopped.
        val onLock: () -> Unit = { runCatching { p.dialog.dismiss() }; result?.let { runCatching { it.dismiss() }; finish() } }
        app.addLockListener(onLock)
        lockListener = onLock
        app.running.add(job) // already while it waits for another job, so that a lock stops it too
        app.jobs.execute {
            val t = Transfers(contentResolver, v, app.settings.treeUri, Stores.hasFileAccess(this))
            val err = runCatching { t.importUris(uris, "", true, job) }.exceptionOrNull()
            app.running.remove(job)
            Stores.forget(this, t.movedPaths)
            app.main.post {
                runCatching { p.dialog.dismiss() }
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                val ok = job.doneItems - job.failed.size
                val lines = ArrayList<String>()
                if (job.cancelled) lines.add("Stopped. Files that were not moved yet are still where they were.")
                err?.let { lines.add(it.message ?: "Something went wrong") }
                if (job.kept.size == ok && ok > 0) lines.add("The app you shared from only gave Vault a copy, so the original is still there. Delete it in that app (in File Manager+: long-press, Delete).")
                else if (job.kept.isNotEmpty()) lines.add("Still to delete in the other app:\n" + job.kept.take(15).joinToString("\n") { "• $it" })
                if (job.failed.isNotEmpty()) lines.add("Not moved:\n" + job.failed.take(15).joinToString("\n") { "• $it" })
                val head = "${if (ok == 1) "1 file" else "$ok files"} now in Vault"
                if (lines.isEmpty()) { toast(head); finish() }
                else if (app.vault == null) { toast(if (job.cancelled) "Stopped: $head, ${uris.size - ok} not moved" else head); finish() }
                else result = Ui.dialog(this).setTitle(head).setMessage(lines.joinToString("\n\n"))
                    .setPositiveButton("OK") { _, _ -> finish() }.setOnCancelListener { finish() }.show()
            }
        }
    }
}
