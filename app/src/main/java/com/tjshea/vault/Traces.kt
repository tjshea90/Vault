package com.tjshea.vault

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import com.tjshea.vault.core.PartList
import com.tjshea.vault.core.Wipe
import java.io.File

/**
 * Nothing about the vault's files stays behind outside the vault. Most of it is never written at all: files are read
 * straight from the vault, their pictures live in memory only (Thumbs), and other apps get an address and a name that
 * say nothing (VaultProvider.addressFor). What is left to do here:
 *  - empty the app's private cache when Vault locks and when it starts (1.1.1 and older kept sealed pictures there);
 *  - remove a half-written copy that a move out of Vault left behind when it was cut off (the app was killed).
 * This never deletes in the vault: the cache folder comes from Android, and a half-written copy counts only while it
 * still has the temporary name Vault gave it and the vault still has the file it was made from.
 */
object Traces {
    private const val PARTS = "parts"
    /** A half-written copy that could not be reached is looked for this long (its disk may be out). */
    private const val PART_AGE_MS = 30L * 24 * 3600 * 1000
    private val PART_NAME = Regex("\\.vault-part-[0-9a-f]{12}")

    fun newPartName(): String = ".vault-part-" + com.tjshea.vault.core.Rand.hex(6)

    /**
     * Android's own, from Android 14 on: a prepared copy of Vault's code that makes it start faster (its classes only,
     * nothing of any file). Deleted, Android would have to make it again after each lock.
     */
    private const val START_IMAGE = "oat_primary"

    /** Empties the private cache. Call on [VaultApp.io], where the index is saved too. */
    fun sweep(c: Context) {
        runCatching { Wipe.empty(c.cacheDir, START_IMAGE) }
        runCatching { File(c.noBackupFilesDir, Settings.CACHE_TMP).delete() }
    }

    private fun list(c: Context) = PartList(File(c.noBackupFilesDir, PARTS))

    /**
     * Notes the half-written copies of one move out ([tree] is the folder Tj picked) while they are being written, so
     * the next start can remove one that a kill left behind. Where that folder cannot be written by its plain path (no
     * access to the storage, an SD card on Android 10, the picker's Downloads place), the permission for it is kept
     * until the move is over, else the next start could not reach it.
     */
    class Parts(private val c: Context, private val tree: Uri, vaultTree: Uri?) {
        private val cr = c.contentResolver
        private val list = list(c)
        /** The notes of this move that stand now, by the copy's temporary name. */
        private val lines = HashMap<String, String>()
        private val byPath = Stores.hasFileAccess(c) && Stores.pathOf(tree)?.let { it.isDirectory && Stores.writable(it) } == true
        /** Kept only when it is not the vault's own folder and nothing else holds it already. */
        private val kept: Boolean = !byPath && tree != vaultTree &&
            runCatching { cr.persistedUriPermissions.none { it.uri == tree } }.getOrDefault(false) &&
            runCatching { cr.takePersistableUriPermission(tree, RW) }.isSuccess

        /**
         * Before the new file [name] (from [newPartName]) for the stored file [blob] is made in the folder [parent]. Only where
         * its path is known already; elsewhere [writing] notes it as soon as it is there (empty until then).
         */
        fun making(parent: Uri, name: String, blob: String) {
            val dir = if (byPath) Stores.pathOfDoc(parent) else null
            if (dir != null) note(parent, name, File(dir, name).path, blob)
        }

        /** Before anything is written into [doc], the new file named [name], made from the stored file [blob]. */
        fun writing(doc: Uri, name: String, blob: String) {
            val path = if (byPath) Stores.pathOfDoc(doc)?.path.orEmpty() else ""
            val noted = lines[name]
            if (noted != null && noted.split('\t')[3] == path) return
            finished(name)
            note(doc, name, path, blob)
        }

        private fun note(doc: Uri, name: String, path: String, blob: String) {
            val line = listOf(System.currentTimeMillis().toString(), name, doc.toString(), path, if (kept) tree.toString() else "", blob).joinToString("\t")
            if ('\n' in line || line.count { it == '\t' } != 5) return
            lines[name] = line
            list.add(line)
        }

        /** The copy [name] has its real name now, or is deleted, or was never made. */
        fun finished(name: String) { lines.remove(name)?.let { list.remove(it) } }

        /** The move out is over. */
        fun close() { if (kept && lines.isEmpty()) runCatching { cr.releasePersistableUriPermission(tree, RW) } }
    }

    private const val RW = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION

    /**
     * Removes what a killed move out left behind. Only at the start of the app, when no move can be running. A copy is
     * removed only while the vault still has the file it was made from, so that whatever a power cut kept or lost of the
     * last steps of a move, this can never remove the only copy there is.
     */
    fun removeParts(c: Context) {
        val list = list(c)
        val all = list.all()
        if (all.isEmpty()) return
        val vaultTree = VaultApp.app.settings.treeUri
        val stored: Set<String> = runCatching { Stores.open(c, vaultTree!!).list().map { it.name }.toSet() }.getOrDefault(emptySet())
        for (line in all) {
            val f = line.split('\t')
            val ours = f.size == 6 && PART_NAME.matches(f[1])
            val done = !ours || (f[5] in stored && runCatching { removePart(c, f[1], Uri.parse(f[2]), f[3]) }.getOrDefault(false))
            val old = f[0].toLongOrNull()?.let { System.currentTimeMillis() - it > PART_AGE_MS } ?: true
            if (!done && !old) continue
            list.remove(line)
            if (ours && f[4].isNotEmpty() && f[4] != vaultTree?.toString() && list.all().none { it.split('\t').getOrNull(4) == f[4] }) {
                runCatching { c.contentResolver.releasePersistableUriPermission(Uri.parse(f[4]), RW) }
            }
        }
    }

    /** True when the half-written copy [name] is gone. Deletes it only when that is still its name. */
    private fun removePart(c: Context, name: String, doc: Uri, path: String): Boolean {
        if (path.isNotEmpty()) {
            val f = File(path)
            if (f.name != name || !Stores.hasFileAccess(c) || f.parentFile?.isDirectory != true) return false
            return !f.exists() || (f.isFile && f.delete())
        }
        val cr = c.contentResolver
        val now = nameOf(cr, doc)
        // Not there: gone for good only when the folder it was in can be read.
        if (now == null) return nameOf(cr, DocumentsContract.buildDocumentUriUsingTree(doc, DocumentsContract.getTreeDocumentId(doc))) != null
        return if (now == name) DocumentsContract.deleteDocument(cr, doc) else true
    }

    private fun nameOf(cr: ContentResolver, doc: Uri): String? = runCatching {
        cr.query(doc, arrayOf(Document.COLUMN_DISPLAY_NAME), null, null, null)?.use { q ->
            val i = q.getColumnIndex(Document.COLUMN_DISPLAY_NAME)
            if (i >= 0 && q.moveToFirst()) q.getString(i) else null
        }
    }.getOrNull()
}
