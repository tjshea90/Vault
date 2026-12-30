package com.tjshea.vault

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.RectF
import android.graphics.pdf.PdfRenderer
import android.media.ExifInterface
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.util.LruCache
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.BaseAdapter
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.MediaController
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.VideoView
import com.tjshea.vault.core.isInside
import java.io.InputStreamReader
import java.util.concurrent.Executors
import kotlin.math.max
import kotlin.math.min

/**
 * Vault's own viewer for pictures, videos, music, PDFs and text. The file never leaves Vault: it is read through
 * Vault's storage provider, unscrambled on the fly, and nothing shows up in another app's recent files.
 */
class ViewerActivity : Activity() {
    companion object {
        const val EXTRA_PATH = "path"
        const val EXTRA_SIBLINGS = "siblings"
        private const val TEXT_LIMIT = 2 * 1024 * 1024

        enum class Mode { IMAGE, MEDIA, PDF, TEXT }

        private val textExt = setOf("txt", "md", "csv", "json", "xml", "log", "ini", "cfg", "conf", "yaml", "yml", "srt", "vtt", "html", "htm", "js", "css", "kt", "java", "py", "sh", "properties", "tsv", "nfo")

        /** True for an ending the text viewer goes by. */
        fun knowsText(ext: String): Boolean = ext in textExt

        /** Which built-in viewer opens [name], or null when another app has to. */
        fun modeOf(name: String): Mode? {
            val m = Files.mime(name)
            val x = Files.ext(name)
            return when {
                m.startsWith("image/") && x != "svg" && x != "psd" -> Mode.IMAGE
                m.startsWith("video/") || m.startsWith("audio/") -> Mode.MEDIA
                x == "pdf" -> Mode.PDF
                x in textExt || m.startsWith("text/") -> Mode.TEXT
                else -> null
            }
        }

        fun intent(c: Context, path: String, siblings: List<String>): Intent {
            val i = Intent(c, ViewerActivity::class.java)
            val boxes = VaultApp.app.vault?.boxes?.list().orEmpty()
            // A search finds files of both kinds: one of an encrypted folder among [siblings] is enough.
            if (boxes.none { b -> isInside(path, b.path) || siblings.any { isInside(it, b.path) } }) return i.putExtra(EXTRA_PATH, path).putExtra(EXTRA_SIBLINGS, siblings.toTypedArray())
            // Android keeps what an intent holds: of a file in an encrypted folder it gets a number only.
            val n = ++handed
            inBox[n] = path to siblings
            return i.putExtra(EXTRA_NUMBER, n)
        }

        /** Vault, or an encrypted folder, was locked. */
        fun forgetNames() = inBox.clear()

        private const val EXTRA_NUMBER = "number"
        private var handed = 0
        /** What the numbers stand for, in memory only: the file a viewer shows now, and those around it. Main thread. */
        private val inBox = HashMap<Int, Pair<String, List<String>>>()
    }

    /** The number this viewer was given for a file in an encrypted folder; 0 for any other file. */
    private var number = 0

    private val app get() = VaultApp.app
    private val ui = Handler(Looper.getMainLooper())
    private val work = Executors.newSingleThreadExecutor()
    private lateinit var root: FrameLayout
    private lateinit var bar: LinearLayout
    private lateinit var title: TextView
    private lateinit var content: FrameLayout
    private lateinit var spinner: ProgressBar
    private var path = ""
    private var siblings: List<String> = emptyList()
    private var closers = ArrayList<() -> Unit>()
    private var video: VideoView? = null
    private val onLock: () -> Unit = { finish() }
    /** The stored file that is shown: it is another one once the file was changed in another app. */
    private var shown: String? = null
    private val onChange: () -> Unit = { showNewer() }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        if (app.vault == null) { finish(); return }
        number = intent.getIntExtra(EXTRA_NUMBER, 0)
        val held = inBox[number]
        path = held?.first ?: state?.getString(EXTRA_PATH) ?: intent.getStringExtra(EXTRA_PATH) ?: run { finish(); return }
        siblings = (held?.second ?: intent.getStringArrayExtra(EXTRA_SIBLINGS)?.toList())?.takeIf { path in it } ?: listOf(path)

        root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        content = FrameLayout(this)
        root.addView(content, FrameLayout.LayoutParams(-1, -1))
        spinner = ProgressBar(this).apply { visibility = View.GONE }
        root.addView(spinner, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
        bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(0xB0000000.toInt())
            setPadding(dp(4), dp(4), dp(4), dp(4))
        }
        bar.addView(iconButton(R.drawable.ic_back, "Back") { finish() })
        title = TextView(this).apply {
            setTextColor(Color.WHITE); textSize = 17f; isSingleLine = true
            ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
            setPadding(dp(8), 0, dp(8), 0)
        }
        bar.addView(title, LinearLayout.LayoutParams(0, -2, 1f))
        bar.addView(iconButton(R.drawable.ic_export, "Open with another app") { openWith() })
        root.addView(bar, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))
        root.setOnApplyWindowInsetsListener { _, insets ->
            @Suppress("DEPRECATION")
            bar.setPadding(dp(4) + insets.systemWindowInsetLeft, dp(4) + insets.systemWindowInsetTop, dp(4) + insets.systemWindowInsetRight, dp(4))
            insets
        }
        setContentView(root)
        app.addLockListener(onLock)
        show(path, state?.getInt("pos") ?: 0)
    }

    override fun onSaveInstanceState(out: Bundle) {
        super.onSaveInstanceState(out)
        if (number == 0) out.putString(EXTRA_PATH, path)
        video?.let { out.putInt("pos", it.currentPosition) }
    }

    override fun onResume() {
        super.onResume()
        app.addChangeListener(onChange)
        showNewer()
    }

    override fun onPause() {
        super.onPause()
        app.removeChangeListener(onChange)
        video?.pause()
    }

    /** Shows the file anew when it was edited in another app and saved since it was opened here. */
    private fun showNewer() {
        val now = app.vault?.entry(path)?.blob ?: return
        if (shown != null && now != shown && modeOf(path) != Mode.MEDIA) show(path)
    }

    override fun onDestroy() {
        super.onDestroy()
        app.removeLockListener(onLock)
        if (isFinishing) inBox.remove(number)
        if (::content.isInitialized) closeContent()
        work.shutdown()
    }

    /** The file's address without its name: Android's own player writes the address in the log when it cannot play it. */
    private fun uri(p: String): Uri {
        val v = app.vault
        val e = v?.entry(p)
        return if (v != null && e != null) VaultProvider.addressFor(v, e) else VaultProvider.uriOf("")
    }

    private fun closeContent() {
        video?.stopPlayback(); video = null
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val c = closers; closers = ArrayList()
        work.execute { for (f in c) runCatching { f() } }
        content.removeAllViews()
    }

    private fun show(p: String, startMs: Int = 0) {
        closeContent()
        path = p
        shown = app.vault?.entry(p)?.blob
        if (number != 0) inBox[number] = p to siblings
        title.text = p.substringAfterLast('/')
        bar.visibility = View.VISIBLE
        when (modeOf(p)) {
            Mode.IMAGE -> showImage(p)
            Mode.MEDIA -> showMedia(p, startMs)
            Mode.PDF -> showPdf(p)
            Mode.TEXT -> showText(p)
            null -> { openWith(); finish() }
        }
    }

    private fun toggleBar() { bar.visibility = if (bar.visibility == View.VISIBLE) View.GONE else View.VISIBLE }

    private fun failed(why: String) {
        spinner.visibility = View.GONE
        content.removeAllViews()
        content.addView(TextView(this).apply {
            setTextColor(Color.WHITE); textSize = 16f; gravity = Gravity.CENTER
            setPadding(dp(32), dp(32), dp(32), dp(32))
            text = "$why\n\nTap the arrow at the top right to open it with another app."
        }, FrameLayout.LayoutParams(-1, -1))
    }

    // ------------------------------------------------------------ pictures

    private val images get() = siblings.filter { modeOf(it) == Mode.IMAGE }

    private fun showImage(p: String) {
        val view = ZoomImageView(this)
        view.onTap = { toggleBar() }
        view.onSwipe = { dir ->
            val list = images
            val i = list.indexOf(path) + dir
            if (i in list.indices) ui.post { show(list[i]) }
        }
        content.addView(view, FrameLayout.LayoutParams(-1, -1))
        spinner.visibility = View.VISIBLE
        val dm = resources.displayMetrics
        val target = max(dm.widthPixels, dm.heightPixels) * 3 / 2
        work.execute {
            val bmp = runCatching { decode(p, target) }.onFailure { android.util.Log.w("Vault", "picture failed", it) }.getOrNull()
            ui.post {
                if (isDestroyed || path != p) { bmp?.recycle(); return@post }
                spinner.visibility = View.GONE
                if (bmp == null) failed("This picture could not be shown.") else view.setBitmap(bmp)
            }
        }
    }

    /**
     * The picture at [p], read straight from the vault (no trip through the storage provider: faster, and it does
     * not depend on Android's file bridge), scaled to about [target] pixels and turned upright.
     */
    private fun decode(p: String, target: Int): Bitmap? {
        val v = app.vault ?: return null
        val e = v.entry(p) ?: return null
        fun stream() = v.reader(e).inputStream().buffered(64 * 1024)
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        stream().use { BitmapFactory.decodeStream(it, null, o) }
        if (o.outWidth <= 0 || o.outHeight <= 0) return null
        var sample = 1
        while (max(o.outWidth, o.outHeight) / (sample * 2) >= target) sample *= 2
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        val bmp = stream().use { BitmapFactory.decodeStream(it, null, opts) } ?: return null
        val rot = runCatching {
            stream().use {
                when (ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
                    ExifInterface.ORIENTATION_ROTATE_90 -> 90f
                    ExifInterface.ORIENTATION_ROTATE_180 -> 180f
                    ExifInterface.ORIENTATION_ROTATE_270 -> 270f
                    else -> 0f
                }
            }
        }.getOrDefault(0f)
        if (rot == 0f) return bmp
        val r = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, Matrix().apply { postRotate(rot) }, true)
        if (r !== bmp) bmp.recycle()
        return r
    }

    // ------------------------------------------------------------ videos and music

    private fun showMedia(p: String, startMs: Int) {
        val isAudio = Files.mime(p).startsWith("audio/")
        val box = FrameLayout(this)
        val v = VideoView(this)
        video = v
        box.addView(v, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER))
        if (isAudio) {
            box.addView(ImageView(this).apply { setImageResource(R.drawable.ic_music); setColorFilter(Color.WHITE) },
                FrameLayout.LayoutParams(dp(120), dp(120), Gravity.CENTER))
        }
        content.addView(box, FrameLayout.LayoutParams(-1, -1))
        val mc = MediaController(this)
        mc.setAnchorView(box)
        v.setMediaController(mc)
        spinner.visibility = View.VISIBLE
        v.setOnPreparedListener { mp ->
            spinner.visibility = View.GONE
            if (startMs > 0) v.seekTo(startMs)
            v.start()
            mc.show(3000)
            mp.setOnCompletionListener { window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON); mc.show(0) }
        }
        v.setOnErrorListener { _, _, _ ->
            failed("This tablet's player can't play this file.")
            true
        }
        box.setOnClickListener { if (mc.isShowing) mc.hide() else mc.show(3000); toggleBar() }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        v.setVideoURI(uri(p))
    }

    // ------------------------------------------------------------ PDFs

    private fun showPdf(p: String) {
        spinner.visibility = View.VISIBLE
        val list = ListView(this).apply {
            divider = null; dividerHeight = dp(8)
            setBackgroundColor(0xFF303030.toInt())
            setOnItemClickListener { _, _, _, _ -> toggleBar() }
        }
        content.addView(list, FrameLayout.LayoutParams(-1, -1))
        work.execute {
            val r = runCatching {
                val fd = contentResolver.openFileDescriptor(uri(p), "r") ?: error("no file")
                fd to PdfRenderer(fd)
            }.onFailure { android.util.Log.w("Vault", "pdf failed", it) }.getOrNull()
            ui.post {
                // On a thread of its own: [work] takes nothing any more once this screen is gone.
                if (isDestroyed || path != p) { r?.let { (fd, pr) -> Thread { runCatching { pr.close(); fd.close() } }.start() }; return@post }
                spinner.visibility = View.GONE
                if (r == null) { failed("This PDF could not be opened (it may be protected with a password)."); return@post }
                val (fd, pr) = r
                closers.add { pr.close(); fd.close() }
                list.adapter = PdfPages(pr)
            }
        }
    }

    private inner class PdfPages(private val pr: PdfRenderer) : BaseAdapter() {
        private val count = pr.pageCount
        private val cache = object : LruCache<Int, Bitmap>(12 * 1024 * 1024) {
            override fun sizeOf(k: Int, b: Bitmap) = b.byteCount
        }
        override fun getCount() = count
        override fun getItem(p: Int) = p
        override fun getItemId(p: Int) = p.toLong()
        override fun getView(p: Int, convert: View?, parent: ViewGroup): View {
            val iv = (convert as? ImageView) ?: ImageView(this@ViewerActivity).apply {
                adjustViewBounds = true; scaleType = ImageView.ScaleType.FIT_CENTER
                setBackgroundColor(Color.WHITE)
            }
            val w = max(parent.width, dp(300))
            iv.tag = p
            val hit = cache.get(p)
            if (hit != null) { iv.setImageBitmap(hit); iv.minimumHeight = 0; return iv }
            iv.setImageDrawable(null)
            iv.minimumHeight = w * 4 / 3
            work.execute {
                val b = runCatching {
                    synchronized(pr) {
                        pr.openPage(p).use { page ->
                            val h = (w.toLong() * page.height / max(1, page.width)).toInt().coerceIn(1, 8000)
                            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                            bmp.eraseColor(Color.WHITE)
                            page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                            bmp
                        }
                    }
                }.getOrNull() ?: return@execute
                ui.post {
                    if (isDestroyed) return@post
                    cache.put(p, b)
                    if (iv.tag == p) { iv.minimumHeight = 0; iv.setImageBitmap(b) }
                }
            }
            return iv
        }
    }

    // ------------------------------------------------------------ text

    private fun showText(p: String) {
        spinner.visibility = View.VISIBLE
        val tv = TextView(this).apply {
            setTextColor(0xFFE8E8E8.toInt()); textSize = 15f
            setTextIsSelectable(true)
            setPadding(dp(16), dp(72), dp(16), dp(24))
            typeface = if (Files.ext(p) in setOf("txt", "md", "srt", "vtt", "nfo")) android.graphics.Typeface.DEFAULT else android.graphics.Typeface.MONOSPACE
        }
        val sv = ScrollView(this).apply { addView(tv) }
        content.addView(sv, FrameLayout.LayoutParams(-1, -1))
        work.execute {
            val r = runCatching {
                app.vault?.let { v -> v.entry(p)?.let { e -> v.reader(e).inputStream() } }?.use { input ->
                    val buf = CharArray(TEXT_LIMIT)
                    val rd = InputStreamReader(input, Charsets.UTF_8)
                    var n = 0
                    while (n < buf.size) { val k = rd.read(buf, n, buf.size - n); if (k < 0) break; n += k }
                    val more = n == buf.size && rd.read() >= 0
                    String(buf, 0, n) + if (more) "\n\n… (only the first 2 MB is shown)" else ""
                }
            }.getOrNull()
            ui.post {
                if (isDestroyed || path != p) return@post
                spinner.visibility = View.GONE
                if (r == null) failed("This file could not be read.") else tv.text = r
            }
        }
    }

    // ------------------------------------------------------------ other apps

    private fun openWith() {
        app.vault?.entry(path)?.let { DefaultApps.ask(this, it) }
    }

    private fun iconButton(icon: Int, desc: String, click: () -> Unit) = ImageButton(this).apply {
        setImageResource(icon); setColorFilter(Color.WHITE)
        contentDescription = desc
        setBackgroundResource(android.R.drawable.list_selector_background)
        layoutParams = LinearLayout.LayoutParams(dp(48), dp(48))
        setOnClickListener { click() }
    }

}

/** A picture that fits the screen, zooms with two fingers or a double tap, pans, and swipes to the next picture. */
class ZoomImageView(c: Context) : ImageView(c) {
    var onTap: () -> Unit = {}
    var onSwipe: (Int) -> Unit = {}
    private val m = Matrix()
    private var base = 1f
    private var bmp: Bitmap? = null

    init { scaleType = ScaleType.MATRIX }

    fun setBitmap(b: Bitmap) {
        bmp?.let { if (it !== b) it.recycle() }
        bmp = b
        setImageBitmap(b)
        fit()
    }

    private fun scale(): Float { val v = FloatArray(9); m.getValues(v); return v[Matrix.MSCALE_X] }

    private fun fit() {
        val b = bmp ?: return
        if (width == 0 || height == 0) return
        base = min(width.toFloat() / b.width, height.toFloat() / b.height)
        m.reset()
        m.postScale(base, base)
        m.postTranslate((width - b.width * base) / 2f, (height - b.height * base) / 2f)
        imageMatrix = m
    }

    private fun clamp() {
        val b = bmp ?: return
        val r = RectF(0f, 0f, b.width.toFloat(), b.height.toFloat())
        m.mapRect(r)
        var dx = 0f; var dy = 0f
        dx = if (r.width() <= width) (width - r.width()) / 2f - r.left else if (r.left > 0) -r.left else if (r.right < width) width - r.right else 0f
        dy = if (r.height() <= height) (height - r.height()) / 2f - r.top else if (r.top > 0) -r.top else if (r.bottom < height) height - r.bottom else 0f
        m.postTranslate(dx, dy)
        imageMatrix = m
    }

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) { super.onSizeChanged(w, h, ow, oh); fit() }

    private val scaler = ScaleGestureDetector(c, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(d: ScaleGestureDetector): Boolean {
            val s = scale()
            val f = (s * d.scaleFactor).coerceIn(base, base * 8f) / s
            m.postScale(f, f, d.focusX, d.focusY)
            clamp()
            return true
        }
    })

    private val gestures = GestureDetector(c, object : GestureDetector.SimpleOnGestureListener() {
        override fun onSingleTapConfirmed(e: MotionEvent): Boolean { onTap(); return true }
        override fun onDoubleTap(e: MotionEvent): Boolean {
            val s = scale()
            val f = (if (s > base * 1.1f) base else base * 2.5f) / s
            m.postScale(f, f, e.x, e.y)
            clamp()
            return true
        }
        override fun onScroll(a: MotionEvent?, b: MotionEvent, dx: Float, dy: Float): Boolean {
            if (scale() <= base * 1.01f) return false
            m.postTranslate(-dx, -dy)
            clamp()
            return true
        }
        override fun onFling(a: MotionEvent?, b: MotionEvent, vx: Float, vy: Float): Boolean {
            if (scale() > base * 1.01f || a == null) return false
            val dx = b.x - a.x
            if (kotlin.math.abs(dx) > width / 6 && kotlin.math.abs(vx) > kotlin.math.abs(vy)) { onSwipe(if (dx < 0) 1 else -1); return true }
            return false
        }
    })

    override fun onTouchEvent(e: MotionEvent): Boolean {
        scaler.onTouchEvent(e)
        if (!scaler.isInProgress) gestures.onTouchEvent(e)
        return true
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        setImageDrawable(null)
        bmp?.recycle(); bmp = null
    }
}
