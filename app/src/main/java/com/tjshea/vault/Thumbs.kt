package com.tjshea.vault

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.media.MediaDataSource
import android.media.MediaMetadataRetriever
import android.os.Build
import android.util.LruCache
import android.widget.ImageView
import com.tjshea.vault.core.ContentReader
import com.tjshea.vault.core.Entry
import com.tjshea.vault.core.Vault
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * Small pictures for images, videos and music covers. Made in the background (about 192 px) while the vault is open
 * and kept in memory only: as bitmaps for what is on the screen, and packed (JPEG, about 10 KB each) for scrolling
 * back. They are never written to the disk, so nothing of them can be left behind, whatever ends the app; when the
 * vault locks they are dropped at once. Only the newest request for a view wins, so fast scrolling never shows the
 * wrong picture.
 */
object Thumbs {
    const val SIZE = 192
    private val mem = object : LruCache<String, Bitmap>(6 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
    }
    /**
     * Room for some 800 pictures (less where Android gives apps little memory); only as many as were looked at since the
     * vault was opened are there.
     */
    private val packed = object : LruCache<String, ByteArray>(minOf(8L * 1024 * 1024, Runtime.getRuntime().maxMemory() / 16).toInt()) {
        override fun sizeOf(key: String, value: ByteArray) = value.size
    }
    private val none = HashSet<String>()
    private val pool = Executors.newFixedThreadPool(2) { r -> Thread(r, "thumbs").apply { priority = Thread.MIN_PRIORITY + 1 } }
    private val seq = AtomicInteger()

    /**
     * Keeps something of [e] only while its vault [v], and the encrypted folder it is in, are open: a picture finished
     * after the lock is not kept ([wipe] or [forget] ran before).
     */
    private fun keep(v: Vault, e: Entry, put: () -> Unit) = synchronized(none) { if (VaultApp.app.vault === v && e.box?.isOpen != false) put() }

    fun canHave(e: Entry): Boolean = !e.isDir && e.blob != null && Files.kind(e) in setOf(Kind.IMAGE, Kind.VIDEO, Kind.AUDIO)

    fun cached(e: Entry): Bitmap? = e.blob?.let { mem.get(it) }

    /** Puts [e]'s picture into [iv] when it is ready; [fallback] runs now (and stays if there is none). */
    fun load(e: Entry, iv: ImageView, fallback: () -> Unit) {
        val blob = e.blob
        if (blob == null || !canHave(e)) { iv.tag = null; fallback(); return }
        mem.get(blob)?.let { iv.tag = blob; show(iv, it); return }
        fallback()
        synchronized(none) { if (blob in none) { iv.tag = null; return } }
        val ticket = "$blob#${seq.incrementAndGet()}"
        iv.tag = ticket
        val v = VaultApp.app.vault ?: return
        pool.execute {
            if (iv.tag != ticket || VaultApp.app.vault !== v) return@execute
            val bmp = get(v, e)
            VaultApp.app.main.post {
                if (iv.tag == ticket && bmp != null && e.box?.isOpen != false) show(iv, bmp)
            }
        }
    }

    private fun show(iv: ImageView, b: Bitmap) {
        iv.imageTintList = null
        iv.setPadding(0, 0, 0, 0)
        iv.scaleType = ImageView.ScaleType.CENTER_CROP
        iv.setImageBitmap(b)
    }

    /** The picture, from memory or made now. Runs off the main thread. */
    fun get(v: Vault, e: Entry): Bitmap? {
        val blob = e.blob ?: return null
        mem.get(blob)?.let { return it }
        packed.get(blob)?.let { jpg ->
            BitmapFactory.decodeByteArray(jpg, 0, jpg.size, BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.RGB_565 })?.let {
                keep(v, e) { mem.put(blob, it) }
                return it
            }
        }
        val made = runCatching { make(v, e) }.getOrNull()
        if (made == null) { keep(v, e) { none.add(blob) }; return null }
        val jpg = pack(made)
        keep(v, e) { mem.put(blob, made); packed.put(blob, jpg) }
        return made
    }

    private fun pack(b: Bitmap): ByteArray = ByteArrayOutputStream(16 * 1024).also { b.compress(Bitmap.CompressFormat.JPEG, 82, it) }.toByteArray()

    /** The picture as JPEG bytes, for the file-manager access (made if needed). */
    fun jpeg(v: Vault, e: Entry): ByteArray? {
        val blob = e.blob ?: return null
        packed.get(blob)?.let { return it }
        return get(v, e)?.let { pack(it) }
    }

    private fun make(v: Vault, e: Entry): Bitmap? = when (Files.kind(e)) {
        Kind.IMAGE -> image(v, e)
        Kind.VIDEO, Kind.AUDIO -> media(v, e)
        else -> null
    }

    private fun image(v: Vault, e: Entry): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        v.reader(e).use { r -> BitmapFactory.decodeStream(r.inputStream().buffered(64 * 1024), null, bounds) }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= SIZE && bounds.outHeight / (sample * 2) >= SIZE) sample *= 2
        val opts = BitmapFactory.Options().apply { inSampleSize = sample; inPreferredConfig = Bitmap.Config.RGB_565 }
        val raw = v.reader(e).use { r -> BitmapFactory.decodeStream(r.inputStream().buffered(64 * 1024), null, opts) } ?: return null
        val rotation = runCatching {
            v.reader(e).use { r ->
                when (ExifInterface(r.inputStream().buffered(64 * 1024)).getAttributeInt(ExifInterface.TAG_ORIENTATION, 1)) {
                    ExifInterface.ORIENTATION_ROTATE_90 -> 90f
                    ExifInterface.ORIENTATION_ROTATE_180 -> 180f
                    ExifInterface.ORIENTATION_ROTATE_270 -> 270f
                    else -> 0f
                }
            }
        }.getOrDefault(0f)
        return fit(raw, rotation)
    }

    private fun media(v: Vault, e: Entry): Bitmap? {
        val mmr = MediaMetadataRetriever()
        val reader = v.reader(e)
        try {
            mmr.setDataSource(ReaderSource(reader))
            mmr.embeddedPicture?.let { pic ->
                val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(pic, 0, pic.size, o)
                var s = 1
                while (o.outWidth / (s * 2) >= SIZE && o.outHeight / (s * 2) >= SIZE) s *= 2
                BitmapFactory.decodeByteArray(pic, 0, pic.size, BitmapFactory.Options().apply { inSampleSize = s })?.let { return fit(it, 0f) }
            }
            if (Files.kind(e) != Kind.VIDEO) return null
            val frame = if (Build.VERSION.SDK_INT >= 27) {
                mmr.getScaledFrameAtTime(2_000_000, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, SIZE * 2, SIZE * 2)
            } else {
                mmr.getFrameAtTime(2_000_000, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
            } ?: mmr.frameAtTime
            return frame?.let { fit(it, 0f) }
        } finally {
            runCatching { mmr.release() }
            runCatching { reader.close() }
        }
    }

    /** Square-ish crop at [SIZE], RGB_565 to halve memory. */
    private fun fit(src: Bitmap, rotation: Float): Bitmap {
        val side = minOf(src.width, src.height)
        val scale = SIZE.toFloat() / side
        val m = Matrix().apply { postScale(scale, scale); if (rotation != 0f) postRotate(rotation) }
        val x = (src.width - side) / 2
        val y = (src.height - side) / 2
        val out = Bitmap.createBitmap(src, x, y, side, side, m, true)
        if (out !== src) src.recycle()
        return if (out.config == Bitmap.Config.RGB_565) out else out.copy(Bitmap.Config.RGB_565, false).also { if (it !== out) out.recycle() }
    }

    private class ReaderSource(private val r: ContentReader) : MediaDataSource() {
        override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
            if (position >= r.size) return -1
            return r.read(position, buffer, offset, size)
        }
        override fun getSize(): Long = r.size
        override fun close() {}
    }

    /** Drops the bitmaps when Vault is not on the screen; the packed pictures too when Android is short of memory. */
    fun trim(short: Boolean) {
        mem.evictAll()
        if (short) packed.evictAll()
        synchronized(none) { none.clear() }
    }

    /** Forgets the pictures of these stored files: their encrypted folder was locked. */
    fun forget(blobs: Set<String>) = synchronized(none) {
        for (k in mem.snapshot().keys) if (k in blobs) mem.remove(k)
        for (k in packed.snapshot().keys) if (k in blobs) packed.remove(k)
        none.removeAll(blobs)
    }

    /** Forgets every picture: when the vault locks ([VaultApp.vault] is null by then, so none is added after), or when Tj asks. */
    fun wipe() = synchronized(none) {
        mem.evictAll()
        packed.evictAll()
        none.clear()
    }
}
