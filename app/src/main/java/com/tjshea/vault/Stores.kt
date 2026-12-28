package com.tjshea.vault

import android.Manifest
import android.content.ContentResolver
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import com.tjshea.vault.core.BlobStore
import com.tjshea.vault.core.FileBlobStore
import com.tjshea.vault.core.KeyFile
import java.io.File

/**
 * Which way Vault reaches its folder. With direct access to the tablet's storage (Android 10: the storage
 * permission; Android 11+: all-files access) the folder is used with plain paths (FileBlobStore): listing, opening
 * and moving are as fast as in any file manager, and files are moved in by renaming them. Without it, or on an SD
 * card (Android 10 lets apps write there only through the picker), the folder is used through the picker's grant
 * (SafBlobStore), as before. Both see the same files, so Vault can switch at any time.
 */
object Stores {
    private const val EXTERNAL = "com.android.externalstorage.documents"

    fun hasFileAccess(c: Context): Boolean =
        if (Build.VERSION.SDK_INT >= 30) Environment.isExternalStorageManager()
        else c.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED &&
            Environment.isExternalStorageLegacy()

    /** The plain path of a storage document id ("primary:Movies/a.mp4"), or null when it is not on this tablet's storage. */
    fun pathOfDocId(id: String): File? {
        val vol = id.substringBefore(':', "")
        if (vol.isEmpty()) return null
        val rel = id.substringAfter(':', "")
        val root = if (vol == "primary") Environment.getExternalStorageDirectory() else File("/storage/$vol")
        return if (rel.isEmpty()) root else File(root, rel)
    }

    /** Folders at a storage root that other apps fill by themselves (photos, downloads, ...). */
    private val SHARED = setOf(
        "android", "dcim", "download", "downloads", "pictures", "movies", "music", "documents", "alarms", "notifications",
        "podcasts", "ringtones", "audiobooks", "recordings", "screenshots",
    )

    /** The path inside its storage of a picked folder ("Download/cache_data"; "" for the storage itself), or null. */
    fun relOf(tree: Uri?): String? {
        if (tree == null || tree.authority != EXTERNAL) return null
        val id = runCatching { DocumentsContract.getTreeDocumentId(tree) }.getOrNull() ?: return null
        return id.substringAfter(':', "").trim('/')
    }

    /**
     * True when [tree] is a folder Android deletes with an app (Android/data, obb or media, Vault's own included):
     * a vault there would be lost on uninstall or "Clear storage".
     */
    fun appOwned(tree: Uri?): Boolean {
        val r = relOf(tree)?.lowercase() ?: return false
        return listOf("android/data", "android/obb", "android/media").any { r == it || r.startsWith("$it/") }
    }

    /**
     * True when the vault folder is one where other apps put their own files (a storage root, Android, DCIM,
     * Download...): anything there is not something Tj moved in to hide, so it is never taken in as the inbox.
     */
    fun sharedFolder(tree: Uri?): Boolean {
        val r = relOf(tree) ?: return false
        if (r.isEmpty()) return true
        val top = r.substringBefore('/').lowercase()
        return ('/' !in r && top in SHARED) || top == "android" && appOwned(tree)
    }

    /** Where the vault folder is, the way a file manager shows it ("Internal storage/Download/cache_data"). */
    fun describe(tree: Uri?, fallback: String): String {
        if (tree == null || tree.authority != EXTERNAL) return fallback
        val id = runCatching { DocumentsContract.getTreeDocumentId(tree) }.getOrNull() ?: return fallback
        val vol = id.substringBefore(':', "")
        val rel = id.substringAfter(':', "").trim('/')
        val root = if (vol == "primary") "Internal storage" else "SD card"
        return if (rel.isEmpty()) root else "$root/$rel"
    }

    /** The plain path of a folder picked with the folder picker, or null. */
    fun pathOf(tree: Uri): File? {
        if (tree.authority != EXTERNAL) return null
        val id = runCatching { DocumentsContract.getTreeDocumentId(tree) }.getOrNull() ?: return null
        return pathOfDocId(id)
    }

    /** The plain path of a document in the tablet's storage ("…/tree/<folder>/document/<file>"), or null. */
    fun pathOfDoc(doc: Uri): File? {
        if (doc.authority != EXTERNAL) return null
        return runCatching { DocumentsContract.getDocumentId(doc) }.getOrNull()?.let { pathOfDocId(it) }
    }

    /** True when files can really be written in [dir] with plain paths (a test file is made and removed). */
    fun writable(dir: File): Boolean = synchronized(this) {
        runCatching {
            // Always the same name: one that a kill in the middle of this left behind (it is empty) goes with the next try.
            val t = File(dir, ".w-vault-test")
            if (t.length() == 0L) t.delete()
            val ok = t.createNewFile()
            if (ok) t.delete()
            ok
        }.getOrDefault(false)
    }

    /** The vault folder [tree], reached the fastest way allowed. */
    fun open(c: Context, tree: Uri): BlobStore {
        val saf = SafBlobStore(c.contentResolver, tree)
        if (!hasFileAccess(c)) return saf
        val dir = pathOf(tree) ?: return saf
        if (!dir.isDirectory || !writable(dir)) return saf
        // Make sure the path is the very folder the picker gave: same key file both ways.
        val viaSaf = saf.readKeyFile()
        val viaPath = runCatching { File(dir, KeyFile.NAME).takeIf { it.isFile }?.readBytes() }.getOrNull()
        if (viaSaf != null && !viaSaf.contentEquals(viaPath)) return saf
        return FileBlobStore(dir)
    }

    /** True when [tree] is on the tablet's own storage, where direct access makes Vault faster. */
    fun couldBeFaster(tree: Uri?): Boolean = tree != null && pathOf(tree)?.path?.startsWith(Environment.getExternalStorageDirectory().path) == true

    /**
     * The plain path behind a file another app handed over (picked in File Manager+, or shared from it), when it
     * can be found for sure: the storage's own documents, a "_data" column, or a path written inside the address
     * (File Manager+ and many file managers do that). Only a file with the same name and size counts.
     */
    fun pathOfUri(cr: ContentResolver, uri: Uri, name: String, size: Long): File? = try {
        findPath(cr, uri, name, size)
    } catch (t: Throwable) {
        null
    }

    private fun findPath(cr: ContentResolver, uri: Uri, name: String, size: Long): File? {
        if (uri.scheme == ContentResolver.SCHEME_FILE) return uri.path?.let { File(it) }?.takeIf { same(it, name, size) }
        if (uri.scheme != ContentResolver.SCHEME_CONTENT) return null
        if (uri.authority == EXTERNAL) {
            val id = runCatching { DocumentsContract.getDocumentId(uri) }.getOrNull()
            val f = id?.let { pathOfDocId(it) }
            if (f != null && same(f, name, size)) return f
        }
        val data = runCatching {
            cr.query(uri, null, null, null, null)?.use { c ->
                val i = c.getColumnIndex("_data")
                if (c.moveToFirst() && i >= 0 && !c.isNull(i)) c.getString(i) else null
            }
        }.getOrNull()
        if (data != null) File(data).let { if (same(it, name, size)) return it }
        val segs = uri.pathSegments
        for (i in segs.indices) {
            val f = File("/" + segs.subList(i, segs.size).joinToString("/"))
            if ((f.path.startsWith("/storage/") || f.path.startsWith("/sdcard/")) && same(f, name, size)) return f
        }
        return null
    }

    /** Only a file with the very name and size another app reported (an unknown size is never trusted). */
    private fun same(f: File, name: String, size: Long): Boolean = size >= 0 && f.isFile && f.name == name && f.length() == size

    /** True when [dir] holds a vault (its key file): never taken into a vault, whichever folder it is. */
    fun holdsVault(dir: File): Boolean = runCatching {
        val k = File(dir, KeyFile.NAME)
        k.isFile && k.length() in 8..4096 && k.inputStream().use { i -> ByteArray(8).also { i.read(it) } }.contentEquals("TJVKEY01".toByteArray())
    }.getOrDefault(false)

    /** Tells the gallery's index that [paths] are gone (they were moved into the vault), so no thumbnail stays. */
    fun forget(c: Context, paths: List<String>) {
        if (paths.isEmpty()) return
        runCatching { android.media.MediaScannerConnection.scanFile(c.applicationContext, paths.toTypedArray(), null, null) }
    }
}
