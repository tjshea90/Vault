package com.tjshea.vault

import android.content.ContentResolver
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.OpenableColumns
import com.tjshea.vault.core.Box
import com.tjshea.vault.core.KeyFile
import com.tjshea.vault.core.CancelledException
import com.tjshea.vault.core.Entry
import com.tjshea.vault.core.NoSpaceException
import com.tjshea.vault.core.Vault
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import com.tjshea.vault.core.FileBlobStore
import java.util.zip.CRC32

/** A long piece of work the screen shows with a progress bar and a Cancel button. */
class Job(val title: String) {
    @Volatile var cancelled = false
    @Volatile var totalBytes = 0L
    @Volatile var doneBytes = 0L
    @Volatile var totalItems = 0
    @Volatile var doneItems = 0
    @Volatile var current = ""
    /** Names whose original could not be removed (the copy in the vault is fine). */
    val kept = ArrayList<String>()
    /** Names that could not be moved or copied, with why. */
    val failed = ArrayList<String>()
    var stoppedForSpace = false
    /** More to say at the end (never a file's name). */
    val notes = ArrayList<String>()
    /** The encrypted folders it works in: it stops when one of them is locked, and then names no file any more. */
    val touched: MutableSet<Box> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    fun add(n: Int) { doneBytes += n }
}

/**
 * Moving files in and out. Every file is copied, read back and checked first; the original is removed only
 * after that, so nothing is lost if the tablet dies half-way. Volume roots are never removed, and the vault's
 * own folder is never taken into the vault.
 */
/** Files changed this recently may still be being written by another app: they are not moved in yet. */
private const val BUSY_MS = 30_000L

class Transfers(
    private val cr: ContentResolver, private val v: Vault, private val vaultTree: Uri?,
    /** True when Vault may use the tablet's storage with plain paths (then files are moved in by renaming them). */
    private val fileAccess: Boolean = false,
) {
    private class Src(val uri: Uri, val name: String, val size: Long, val modified: Long, val isDir: Boolean, val docId: String?, val rel: String)

    private val vaultDocId: String? = vaultTree?.let { runCatching { DocumentsContract.getTreeDocumentId(it) }.getOrNull() }
    private val vaultAuthority: String? = vaultTree?.authority

    private fun insideVaultFolder(authority: String?, docId: String?): Boolean {
        // Vault's own storage place (VaultProvider) is the vault itself: never a source or a destination.
        if (authority == VaultProvider.AUTHORITY) return true
        if (docId == null || vaultDocId == null || authority != vaultAuthority) return false
        return docId == vaultDocId || docId.startsWith("$vaultDocId/")
    }

    // ------------------------------------------------------------ in

    /** The encrypted folder that what comes in with [job] is meant for: it goes there or nowhere, whatever becomes of the folder meanwhile. */
    private fun into(job: Job): Box? = job.touched.firstOrNull()

    /** Files picked one by one (the picker, or shared from another app). */
    fun importUris(uris: List<Uri>, destDir: String, move: Boolean, job: Job) {
        val list = ArrayList<Src>()
        for (u in uris) {
            val s = describe(u)
            if (s != null) list.add(s)
            else { job.failed.add("${u.lastPathSegment?.substringAfterLast('/') ?: "A file"}: it could not be read"); job.doneItems++ }
        }
        job.totalItems = uris.size
        job.totalBytes = list.sumOf { maxOf(0, it.size) }
        for (s in list) {
            if (job.cancelled || job.stoppedForSpace) break
            if (insideVaultFolder(s.uri.authority, s.docId)) { job.failed.add("${s.name}: it is part of the vault's own folder"); job.doneItems++; continue }
            if (importOne(s, destDir, move, job)) job.doneItems++
        }
    }

    private fun describe(uri: Uri): Src? = runCatching {
        var name = uri.lastPathSegment?.substringAfterLast('/') ?: "file"
        var size = -1L
        var modified = System.currentTimeMillis()
        cr.query(uri, null, null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                c.getColumnIndex(OpenableColumns.DISPLAY_NAME).takeIf { it >= 0 }?.let { i -> c.getString(i)?.let { name = it } }
                c.getColumnIndex(OpenableColumns.SIZE).takeIf { it >= 0 && !c.isNull(it) }?.let { size = c.getLong(it) }
                c.getColumnIndex(Document.COLUMN_LAST_MODIFIED).takeIf { it >= 0 && !c.isNull(it) }?.let { val m = c.getLong(it); if (m > 0) modified = m }
            }
        }
        Src(uri, name, size, modified, false, documentId(uri), name)
    }.getOrNull()

    /**
     * The document id when [uri] looks like a storage-provider document ("…/document/<id>"), else null. Read from
     * the address itself: DocumentsContract.isDocumentUri needs a Context (passing null crashes on Android 10) and
     * a package lookup that Android 11+ hides.
     */
    private fun documentId(uri: Uri): String? {
        if (uri.scheme != ContentResolver.SCHEME_CONTENT) return null
        val p = uri.pathSegments
        val ok = (p.size == 2 && p[0] == "document") || (p.size == 4 && p[0] == "tree" && p[2] == "document")
        return if (ok) runCatching { DocumentsContract.getDocumentId(uri) }.getOrNull() else null
    }

    /** False when it was stopped before this file was in the vault (its original is where it was): then it does not count. */
    private fun importOne(s: Src, destDir: String, move: Boolean, job: Job): Boolean {
        job.current = s.name
        try {
            // A file File Manager+ (or the storage itself) points to by its path: moved in at once, nothing copied.
            if (move && fileAccess) {
                val f = Stores.pathOfUri(cr, s.uri, s.name, s.size)
                if (f != null && !insideVault(f)) {
                    // Still being written by another app (a download, a copy): taking it now would cut it off.
                    if (recentlyWritten(f)) { job.failed.add("${s.name}: it is still being written; add it again in a minute"); return true }
                    if (moveInPath(f, destDir, s.name, job)) return true
                    // Into an encrypted folder nothing is renamed: copied and checked, then the original goes by its path.
                    if (into(job) != null || v.boxes.over(destDir) != null) { copyInPath(f, destDir, s.name, true, job) { removeOriginal(s.uri) }; return true }
                }
            }
            val input = cr.openInputStream(s.uri) ?: throw IOException("cannot be read")
            input.use { v.importStream(destDir, s.name, it, s.size, s.modified, { n -> job.add(n) }, { job.cancelled }, into(job)) }
            if (move && !removeOriginal(s.uri)) synchronized(job.kept) { job.kept.add(s.name) }
        } catch (e: CancelledException) {
            job.cancelled = true
            return false
        } catch (e: NoSpaceException) {
            job.stoppedForSpace = true
            job.failed.add("${s.name}: not enough free space")
        } catch (e: Throwable) {
            job.failed.add("${s.name}: ${e.message ?: "failed"}")
        }
        return true
    }

    /**
     * Removes the original and checks it is really gone: deleteDocument says yes to an app whose provider ignores
     * the request, so a "yes" alone is not trusted.
     */
    private fun removeOriginal(uri: Uri): Boolean = runCatching {
        documentId(uri) != null && DocumentsContract.deleteDocument(cr, uri) && !stillThere(uri)
    }.getOrDefault(false)

    private fun stillThere(uri: Uri): Boolean = runCatching {
        cr.query(uri, arrayOf(Document.COLUMN_DOCUMENT_ID), null, null, null)?.use { it.moveToFirst() } ?: false
    }.getOrDefault(false)

    /** Changed in the last half minute: another app may still be writing it. (A date far in the future is a bad clock.) */
    private fun recentlyWritten(f: File): Boolean = (System.currentTimeMillis() - f.lastModified()) in -5_000L until BUSY_MS

    /** A whole folder picked with the folder picker: its tree is rebuilt inside [destDir]. */
    fun importTree(tree: Uri, destDir: String, move: Boolean, job: Job) {
        val rootId = DocumentsContract.getTreeDocumentId(tree)
        if (insideVaultFolder(tree.authority, rootId)) throw IOException("That is the vault's own folder")
        if (fileAccess) Stores.pathOf(tree)?.takeIf { it.isDirectory && !rootId.endsWith(":") }?.let { importPaths(listOf(it), destDir, move, job); return }
        val rootName = queryName(DocumentsContract.buildDocumentUriUsingTree(tree, rootId)) ?: rootId.substringAfterLast('/').substringAfter(':').ifEmpty { "Folder" }
        val all = ArrayList<Src>()
        walk(tree, rootId, "", all, job)
        val files = all.filter { !it.isDir }
        job.totalItems = files.size
        job.totalBytes = files.sumOf { maxOf(0, it.size) }

        val made = HashMap<String, String>() // relative folder -> path in the vault
        made[""] = v.mkdir(destDir, rootName, into(job)).path
        for (d in all.filter { it.isDir }.sortedBy { it.rel.count { c -> c == '/' } }) {
            if (job.cancelled) return
            val parent = made[d.rel.substringBeforeLast('/', "")] ?: continue
            made[d.rel] = v.mkdir(parent, d.name, into(job)).path
        }
        for (f in files) {
            if (job.cancelled || job.stoppedForSpace) break
            val dir = made[f.rel.substringBeforeLast('/', "")] ?: made[""]!!
            if (importOne(f, dir, move, job)) job.doneItems++
        }
        if (move && !job.cancelled) {
            // Remove the emptied folders, deepest first; never a volume root, never one that still has files.
            val dirs = all.filter { it.isDir }.sortedByDescending { it.rel.count { c -> c == '/' } }
            for (d in dirs) removeIfEmpty(tree, d.docId!!)
            if (!rootId.endsWith(":")) removeIfEmpty(tree, rootId)
        }
    }

    /** Lists the folder [docId] into [out]; false (and nothing listed) when it holds a vault. */
    private fun walk(tree: Uri, docId: String, rel: String, out: ArrayList<Src>, job: Job): Boolean {
        val kids = DocumentsContract.buildChildDocumentsUriUsingTree(tree, docId)
        val cols = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE, Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED)
        val found = ArrayList<Src>()
        cr.query(kids, cols, null, null, null)?.use { c ->
            // Columns by name: a provider may return more columns, or in another order, than asked for.
            val iId = c.getColumnIndex(Document.COLUMN_DOCUMENT_ID)
            val iName = c.getColumnIndex(Document.COLUMN_DISPLAY_NAME)
            val iMime = c.getColumnIndex(Document.COLUMN_MIME_TYPE)
            val iSize = c.getColumnIndex(Document.COLUMN_SIZE)
            val iMod = c.getColumnIndex(Document.COLUMN_LAST_MODIFIED)
            if (iId < 0 || iName < 0 || iMime < 0) throw IOException("That folder could not be listed")
            while (c.moveToNext()) {
                if (job.cancelled) return true
                val id = c.getString(iId) ?: continue
                val name = c.getString(iName) ?: continue
                if (insideVaultFolder(tree.authority, id)) continue
                val isDir = c.getString(iMime) == Document.MIME_TYPE_DIR
                val size = if (iSize < 0 || c.isNull(iSize)) -1L else c.getLong(iSize)
                val mod = if (iMod < 0 || c.isNull(iMod)) System.currentTimeMillis() else c.getLong(iMod)
                val childRel = if (rel.isEmpty()) name else "$rel/$name"
                found.add(Src(DocumentsContract.buildDocumentUriUsingTree(tree, id), name, size, mod, isDir, id, childRel))
            }
        }
        // A folder holding a vault's key file is a vault (an older one, or this one reached another way): never taken in.
        if (found.any { !it.isDir && it.name == KeyFile.NAME }) {
            if (rel.isEmpty()) throw IOException("That folder holds a vault; it was left as it is")
            job.failed.add("$rel: it holds a vault, so it was left as it is")
            return false
        }
        for (s in found) {
            // Paths are kept relative to the picked folder ("Sub/file.mp4"), the picked folder itself being "".
            if (!s.isDir) { out.add(s); continue }
            val sub = ArrayList<Src>()
            if (walk(tree, s.docId!!, s.rel, sub, job)) { out.add(s); out.addAll(sub) }
        }
        return true
    }

    private fun removeIfEmpty(tree: Uri, docId: String) {
        runCatching {
            val kids = DocumentsContract.buildChildDocumentsUriUsingTree(tree, docId)
            val empty = cr.query(kids, arrayOf(Document.COLUMN_DOCUMENT_ID), null, null, null)?.use { it.count == 0 } ?: false
            if (empty) DocumentsContract.deleteDocument(cr, DocumentsContract.buildDocumentUriUsingTree(tree, docId))
        }
    }

    private fun queryName(uri: Uri): String? = runCatching {
        cr.query(uri, arrayOf(Document.COLUMN_DISPLAY_NAME), null, null, null)?.use { c -> val i = c.getColumnIndex(Document.COLUMN_DISPLAY_NAME); if (i >= 0 && c.moveToFirst()) c.getString(i) else null }
    }.getOrNull()

    // ------------------------------------------------------------ in, with plain paths (the in-app picker)

    /** The vault's own folder as a plain path, when it has one. */
    private val vaultDir: File? = (v.store as? FileBlobStore)?.dir ?: vaultTree?.let { Stores.pathOf(it) }

    private fun canon(f: File): String = runCatching { f.canonicalPath }.getOrDefault(f.absolutePath)

    /** True for the vault's own folder (or any folder holding a vault key file) and anything in it. */
    private fun insideVault(f: File): Boolean {
        if (f.isDirectory && Stores.holdsVault(f)) return true
        val vd = vaultDir ?: return false
        val a = canon(f)
        val b = canon(vd)
        return a == b || a.startsWith("$b/")
    }

    /** Old paths of files moved in by renaming: the gallery's index is told they are gone. */
    val movedPaths = ArrayList<String>()

    private fun holdsVault(d: File): Boolean {
        val vd = vaultDir ?: return false
        return canon(vd).startsWith(canon(d) + "/")
    }

    /**
     * Moves the file [f] into [destDir] by renaming it (instant, see Vault.adopt); false when it cannot be renamed
     * in (another disk), so the caller copies it.
     */
    private fun moveInPath(f: File, destDir: String, name: String, job: Job): Boolean {
        if (into(job) != null) return false
        val len = f.length()
        val path = f.path
        v.adopt(destDir, name, f.lastModified(), len, { v.store.moveOutFile(it, path) }) { tmp -> v.store.moveInFile(path, tmp) } ?: return false
        job.add(minOf(len, Int.MAX_VALUE.toLong()).toInt())
        synchronized(movedPaths) { movedPaths.add(path) }
        return true
    }

    /** Copies the file [f] in and checks it; then, for a [move], deletes it: by its path, or else [otherwise] (an SD card on Android 10). */
    private fun copyInPath(f: File, destDir: String, name: String, move: Boolean, job: Job, otherwise: () -> Boolean = { false }) {
        val size = f.length()
        FileInputStream(f).use { v.importStream(destDir, name, it, size, f.lastModified(), { n -> job.add(n) }, { job.cancelled }, into(job)) }
        if (move && !f.delete() && !otherwise()) synchronized(job.kept) { job.kept.add(name) }
        if (move) synchronized(movedPaths) { movedPaths.add(f.path) }
    }

    /**
     * Files and whole folders picked in Vault's own picker (plain paths). Folders are rebuilt inside [destDir] with
     * everything in them. When moving, each file is renamed into the vault (instant) or, from another disk, copied,
     * checked and then deleted; emptied folders are removed afterwards. The vault's own folder is never taken.
     */
    fun importPaths(paths: List<File>, destDir: String, move: Boolean, job: Job) {
        class P(val f: File, val rel: String)
        val dirs = ArrayList<P>()
        val files = ArrayList<P>()
        fun walk(d: File, rel: String) {
            if (job.cancelled) return
            for (c in d.listFiles().orEmpty().sortedBy { it.name }) {
                if (insideVault(c)) continue
                val r = "$rel/${c.name}"
                if (c.isDirectory) { dirs.add(P(c, r)); walk(c, r) } else if (c.isFile) files.add(P(c, r))
            }
        }
        for (p in paths) {
            if (insideVault(p)) { job.failed.add("${p.name}: it is part of the vault's own folder"); continue }
            if (p.isDirectory) { dirs.add(P(p, p.name)); walk(p, p.name) }
            else if (p.isFile) files.add(P(p, p.name))
            else job.failed.add("${p.name}: it is gone")
        }
        job.totalItems = files.size
        job.totalBytes = files.sumOf { it.f.length() }
        val made = HashMap<String, String>()
        for (d in dirs.sortedBy { it.rel.count { c -> c == '/' } }) {
            if (job.cancelled) return
            val parentRel = d.rel.substringBeforeLast('/', "")
            val parent = if (parentRel.isEmpty()) destDir else made[parentRel] ?: continue
            made[d.rel] = runCatching { v.mkdir(parent, d.f.name, into(job)).path }.getOrElse { job.failed.add("${d.f.name}: ${it.message}"); continue }
        }
        for (p in files) {
            if (job.cancelled || job.stoppedForSpace) break
            val parentRel = p.rel.substringBeforeLast('/', "")
            val dir = if (parentRel.isEmpty()) destDir else made[parentRel] ?: continue
            job.current = p.f.name
            try {
                // A file written to in the last half minute may still be downloading or being copied: left for later.
                if (recentlyWritten(p.f)) {
                    job.failed.add("${p.f.name}: it is still being written; add it again in a minute")
                    job.doneItems++
                    continue
                }
                val moved = move && moveInPath(p.f, dir, p.f.name, job)
                if (!moved) copyInPath(p.f, dir, p.f.name, move, job)
            } catch (e: CancelledException) {
                job.cancelled = true
                break
            } catch (e: NoSpaceException) {
                job.stoppedForSpace = true
                job.failed.add("${p.f.name}: not enough free space")
            } catch (e: Throwable) {
                job.failed.add("${p.f.name}: ${e.message ?: "failed"}")
            }
            job.doneItems++
        }
        if (move && !job.cancelled) {
            // Emptied folders, deepest first; never one that still holds something (or the vault).
            for (d in dirs.sortedByDescending { it.rel.count { c -> c == '/' } }) {
                if (!holdsVault(d.f) && d.f.list()?.isEmpty() == true) d.f.delete()
            }
        }
    }

    // ------------------------------------------------------------ out

    /** Notes half-written copies while they are being written (null in tests). */
    private var parts: Traces.Parts? = null

    /** Copies (or moves) [paths] into a folder picked with the folder picker, checking every copy. */
    fun export(paths: List<String>, tree: Uri, move: Boolean, job: Job, noting: Traces.Parts? = null) {
        parts = noting
        val rootId = DocumentsContract.getTreeDocumentId(tree)
        if (insideVaultFolder(tree.authority, rootId)) throw IOException("Pick a folder outside the vault's own folder")
        val top = paths.mapNotNull { v.entry(it) }
        val files = top.flatMap { if (it.isDir) v.descendants(it.path).filter { d -> !d.isDir } else listOf(it) }
        job.totalItems = files.size
        job.totalBytes = files.sumOf { it.size }
        val rootUri = DocumentsContract.buildDocumentUriUsingTree(tree, rootId)
        for (e in top) {
            if (job.cancelled) break
            if (e.isDir) exportDir(e, rootUri, move, job) else exportFile(e, rootUri, move, job)
        }
    }

    private fun exportDir(d: Entry, parentUri: Uri, move: Boolean, job: Job) {
        // A locked encrypted folder looks empty: it is left where it is, never made out there and never deleted here.
        if (d.isBox && d.box?.isOpen != true) { job.failed.add("${d.name}: this encrypted folder is locked, so it stayed in the vault. Open it first."); job.doneItems++; return }
        val dirUri = runCatching { DocumentsContract.createDocument(cr, parentUri, Document.MIME_TYPE_DIR, d.name) }.getOrNull()
        if (dirUri == null) { job.failed.add("${d.name}: the folder could not be made there"); return }
        for (c in v.children(d.path)) {
            if (job.cancelled) return
            if (c.isDir) exportDir(c, dirUri, move, job) else exportFile(c, dirUri, move, job)
        }
        if (!move || job.cancelled || v.descendants(d.path).any { !it.isDir }) return
        // An encrypted folder goes only when a fresh look at the disk finds nothing of it; one that holds such a folder stays with it.
        if (d.isBox) d.box?.let { v.boxes.removeIfEmpty(it) } else if (v.boxes.under(d.path).isEmpty()) v.delete(listOf(d.path))
    }

    /**
     * Copies [e] out under a hidden temporary name, reads it back and checks it, and only then gives it
     * its real name (and, for a move, removes it from the vault). A copy cut off by a crash or a full disk
     * never looks like a finished file, and the vault keeps its own copy until the check has passed.
     * Where the destination cannot rename, the file is written under its real name as before.
     */
    private fun exportFile(e: Entry, parentUri: Uri, move: Boolean, job: Job) {
        job.current = e.name
        var made: Uri? = null
        val temp = Traces.newPartName()
        var noted: String? = temp // null once [made] is not the noted copy
        try {
            val blob = e.blob ?: throw IOException("is not a file")
            parts?.making(parentUri, temp, blob)
            val part = DocumentsContract.createDocument(cr, parentUri, "application/octet-stream", temp) ?: throw IOException("could not be made there")
            made = part
            parts?.writing(part, temp, blob)
            writeAndCheck(e, part, job)
            val named = runCatching { DocumentsContract.renameDocument(cr, part, e.name) }.getOrNull()
            if (named == null) {
                // This place cannot rename: write it again under its real name.
                discard(part, temp)
                noted = null
                made = DocumentsContract.createDocument(cr, parentUri, Files.mime(e.name), e.name) ?: throw IOException("could not be made there")
                writeAndCheck(e, made, job)
            }
            made = null
            // The new name is on the disk before the vault's copy goes: a power cut now must not leave only a hidden
            // temporary name behind (a rename alone can still be undone by it).
            if (move && named != null) syncToDisk(named)
            if (named != null) parts?.finished(temp)
            if (move) v.removeAfterExport(e)
            job.doneItems++
        } catch (x: CancelledException) {
            job.cancelled = true
            made?.let { discard(it, noted) }
        } catch (x: Throwable) {
            made?.let { discard(it, noted) }
            job.failed.add("${e.name}: ${x.message ?: "failed"}")
            job.doneItems++
        }
    }

    /** Deletes a copy that was not finished; when that fails, its note stays and the next start tries again. */
    private fun discard(doc: Uri, noted: String?) {
        if (runCatching { DocumentsContract.deleteDocument(cr, doc) }.getOrDefault(false) && noted != null) parts?.finished(noted)
    }

    private fun sync(fd: java.io.FileDescriptor) {
        try { android.system.Os.fsync(fd) } catch (x: android.system.ErrnoException) {
            if (x.errno != android.system.OsConstants.EINVAL && x.errno != android.system.OsConstants.EROFS) throw IOException("could not be saved to the disk", x)
        }
    }

    /** Opened for reading only: nothing in the finished copy is touched. */
    private fun syncToDisk(doc: Uri) {
        (cr.openFileDescriptor(doc, "r") ?: throw IOException("could not be opened again")).use { sync(it.fileDescriptor) }
    }

    private fun writeAndCheck(e: Entry, to: Uri, job: Job) {
        val pfd = cr.openFileDescriptor(to, "w") ?: throw IOException("cannot be written")
        val crc = pfd.use { fd ->
            val out = java.io.FileOutputStream(fd.fileDescriptor)
            val c = v.exportTo(e, out, { n -> job.add(n) }, { job.cancelled })
            out.flush()
            // On the disk before the vault's copy can be removed: a power cut right after a move out must not empty it.
            sync(fd.fileDescriptor)
            c
        }
        val back = CRC32()
        var len = 0L
        (cr.openInputStream(to) ?: throw IOException("cannot be read back")).use { inp ->
            val buf = ByteArray(128 * 1024)
            while (true) {
                if (job.cancelled) throw CancelledException()
                val n = inp.read(buf); if (n < 0) break; back.update(buf, 0, n); len += n
            }
        }
        if (len != e.size || back.value != crc) throw IOException("the copy did not match; the vault kept it")
    }

}
