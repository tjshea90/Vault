package com.tjshea.vault

import android.content.ContentResolver
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.OpenableColumns
import com.tjshea.vault.core.CancelledException
import com.tjshea.vault.core.Entry
import com.tjshea.vault.core.NoSpaceException
import com.tjshea.vault.core.Vault
import java.io.IOException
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
    fun add(n: Int) { doneBytes += n }
}

/**
 * Moving files in and out. Every file is copied, read back and checked first; the original is removed only
 * after that, so nothing is lost if the tablet dies half-way. Volume roots are never removed, and the vault's
 * own folder is never taken into the vault.
 */
class Transfers(private val cr: ContentResolver, private val v: Vault, private val vaultTree: Uri?) {
    private class Src(val uri: Uri, val name: String, val size: Long, val modified: Long, val isDir: Boolean, val docId: String?, val rel: String)

    private val vaultDocId: String? = vaultTree?.let { runCatching { DocumentsContract.getTreeDocumentId(it) }.getOrNull() }
    private val vaultAuthority: String? = vaultTree?.authority

    private fun insideVaultFolder(authority: String?, docId: String?): Boolean {
        if (docId == null || vaultDocId == null || authority != vaultAuthority) return false
        return docId == vaultDocId || docId.startsWith("$vaultDocId/")
    }

    // ------------------------------------------------------------ in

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
            importOne(s, destDir, move, job)
            job.doneItems++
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

    private fun importOne(s: Src, destDir: String, move: Boolean, job: Job) {
        job.current = s.name
        try {
            val input = cr.openInputStream(s.uri) ?: throw IOException("cannot be read")
            input.use { v.importStream(destDir, s.name, it, s.size, s.modified, { n -> job.add(n) }, { job.cancelled }) }
            if (move && !removeOriginal(s.uri)) synchronized(job.kept) { job.kept.add(s.name) }
        } catch (e: CancelledException) {
            job.cancelled = true
        } catch (e: NoSpaceException) {
            job.stoppedForSpace = true
            job.failed.add("${s.name}: not enough free space")
        } catch (e: Throwable) {
            job.failed.add("${s.name}: ${e.message ?: "failed"}")
        }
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

    /** A whole folder picked with the folder picker: its tree is rebuilt inside [destDir]. */
    fun importTree(tree: Uri, destDir: String, move: Boolean, job: Job) {
        val rootId = DocumentsContract.getTreeDocumentId(tree)
        if (insideVaultFolder(tree.authority, rootId)) throw IOException("That is the vault's own folder")
        val rootName = queryName(DocumentsContract.buildDocumentUriUsingTree(tree, rootId)) ?: rootId.substringAfterLast('/').substringAfter(':').ifEmpty { "Folder" }
        val all = ArrayList<Src>()
        walk(tree, rootId, "", all, job)
        val files = all.filter { !it.isDir }
        job.totalItems = files.size
        job.totalBytes = files.sumOf { maxOf(0, it.size) }

        val made = HashMap<String, String>() // relative folder -> path in the vault
        made[""] = v.mkdir(destDir, rootName).path
        for (d in all.filter { it.isDir }.sortedBy { it.rel.count { c -> c == '/' } }) {
            if (job.cancelled) return
            val parent = made[d.rel.substringBeforeLast('/', "")] ?: continue
            made[d.rel] = v.mkdir(parent, d.name).path
        }
        for (f in files) {
            if (job.cancelled || job.stoppedForSpace) break
            val dir = made[f.rel.substringBeforeLast('/', "")] ?: made[""]!!
            importOne(f, dir, move, job)
            job.doneItems++
        }
        if (move && !job.cancelled) {
            // Remove the emptied folders, deepest first; never a volume root, never one that still has files.
            val dirs = all.filter { it.isDir }.sortedByDescending { it.rel.count { c -> c == '/' } }
            for (d in dirs) removeIfEmpty(tree, d.docId!!)
            if (!rootId.endsWith(":")) removeIfEmpty(tree, rootId)
        }
    }

    private fun walk(tree: Uri, docId: String, rel: String, out: ArrayList<Src>, job: Job) {
        val kids = DocumentsContract.buildChildDocumentsUriUsingTree(tree, docId)
        val cols = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE, Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED)
        val found = ArrayList<Src>()
        cr.query(kids, cols, null, null, null)?.use { c ->
            while (c.moveToNext()) {
                if (job.cancelled) return
                val id = c.getString(0) ?: continue
                val name = c.getString(1) ?: continue
                if (insideVaultFolder(tree.authority, id)) continue
                val isDir = c.getString(2) == Document.MIME_TYPE_DIR
                val size = if (c.isNull(3)) -1L else c.getLong(3)
                val mod = if (c.isNull(4)) System.currentTimeMillis() else c.getLong(4)
                val childRel = if (rel.isEmpty()) name else "$rel/$name"
                found.add(Src(DocumentsContract.buildDocumentUriUsingTree(tree, id), name, size, mod, isDir, id, childRel))
            }
        }
        for (s in found) {
            // Paths are kept relative to the picked folder ("Sub/file.mp4"), the picked folder itself being "".
            out.add(s)
            if (s.isDir) walk(tree, s.docId!!, s.rel, out, job)
        }
    }

    private fun removeIfEmpty(tree: Uri, docId: String) {
        runCatching {
            val kids = DocumentsContract.buildChildDocumentsUriUsingTree(tree, docId)
            val empty = cr.query(kids, arrayOf(Document.COLUMN_DOCUMENT_ID), null, null, null)?.use { it.count == 0 } ?: false
            if (empty) DocumentsContract.deleteDocument(cr, DocumentsContract.buildDocumentUriUsingTree(tree, docId))
        }
    }

    private fun queryName(uri: Uri): String? = runCatching {
        cr.query(uri, arrayOf(Document.COLUMN_DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null }
    }.getOrNull()

    // ------------------------------------------------------------ out

    /** Copies (or moves) [paths] into a folder picked with the folder picker, checking every copy. */
    fun export(paths: List<String>, tree: Uri, move: Boolean, job: Job) {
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
        val dirUri = runCatching { DocumentsContract.createDocument(cr, parentUri, Document.MIME_TYPE_DIR, d.name) }.getOrNull()
        if (dirUri == null) { job.failed.add("${d.name}: the folder could not be made there"); return }
        for (c in v.children(d.path)) {
            if (job.cancelled) return
            if (c.isDir) exportDir(c, dirUri, move, job) else exportFile(c, dirUri, move, job)
        }
        if (move && !job.cancelled && v.descendants(d.path).none { !it.isDir }) v.delete(listOf(d.path))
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
        try {
            val temp = ".vault-part-" + com.tjshea.vault.core.Rand.hex(6)
            made = DocumentsContract.createDocument(cr, parentUri, "application/octet-stream", temp) ?: throw IOException("could not be made there")
            writeAndCheck(e, made, job)
            val named = runCatching { DocumentsContract.renameDocument(cr, made, e.name) }.getOrNull()
            if (named == null) {
                // This place cannot rename: write it again under its real name.
                runCatching { DocumentsContract.deleteDocument(cr, made) }
                made = DocumentsContract.createDocument(cr, parentUri, Files.mime(e.name), e.name) ?: throw IOException("could not be made there")
                writeAndCheck(e, made, job)
            }
            made = null
            if (move) v.removeAfterExport(e)
            job.doneItems++
        } catch (x: CancelledException) {
            job.cancelled = true
            made?.let { runCatching { DocumentsContract.deleteDocument(cr, it) } }
        } catch (x: Throwable) {
            made?.let { runCatching { DocumentsContract.deleteDocument(cr, it) } }
            job.failed.add("${e.name}: ${x.message ?: "failed"}")
            job.doneItems++
        }
    }

    private fun writeAndCheck(e: Entry, to: Uri, job: Job) {
        val crc = (cr.openOutputStream(to, "w") ?: throw IOException("cannot be written")).use { out ->
            v.exportTo(e, out, { n -> job.add(n) }, { job.cancelled })
        }
        val back = CRC32()
        var len = 0L
        (cr.openInputStream(to) ?: throw IOException("cannot be read back")).use { inp ->
            val buf = ByteArray(128 * 1024)
            while (true) { val n = inp.read(buf); if (n < 0) break; back.update(buf, 0, n); len += n }
        }
        if (len != e.size || back.value != crc) throw IOException("the copy did not match; the vault kept it")
    }

}
