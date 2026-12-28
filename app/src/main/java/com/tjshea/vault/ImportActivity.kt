package com.tjshea.vault

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Typeface
import android.media.ThumbnailUtils
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.util.LruCache
import android.util.Size
import android.view.Gravity
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import java.io.File
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Vault's own picker of the tablet's files, for adding whole folders and many files at once, the way File
 * Manager+ shows them: folders first, tap a folder to open it, tick files and folders (a ticked folder brings
 * everything in it), then Move into Vault. Needs direct storage access (Stores.hasFileAccess). Moving is instant
 * on the same storage (files are renamed into the vault). Returns the picked paths to MainActivity.
 */
class ImportActivity : Activity() {
    companion object {
        const val EXTRA_PATHS = "paths"
        const val EXTRA_MOVE = "move"
        const val EXTRA_DEST = "dest"
        const val EXTRA_VAULT_DIR = "vaultDir"

        fun intent(c: Context, destLabel: String, vaultDir: String?) =
            Intent(c, ImportActivity::class.java).putExtra(EXTRA_DEST, destLabel).putExtra(EXTRA_VAULT_DIR, vaultDir)

        /** The tablet's storage places: internal storage first, then SD cards. */
        fun roots(c: Context): List<Pair<String, File>> {
            val out = ArrayList<Pair<String, File>>()
            out.add("Internal storage" to Environment.getExternalStorageDirectory())
            for (d in c.getExternalFilesDirs(null).orEmpty().drop(1)) {
                if (d == null) continue
                val p = d.path.substringBefore("/Android/data/")
                if (p != d.path) out.add("SD card" to File(p))
            }
            return out
        }

        private val thumbs = object : LruCache<String, Bitmap>(6 * 1024 * 1024) {
            override fun sizeOf(key: String, value: Bitmap) = value.byteCount
        }
        fun forgetThumbs() = thumbs.evictAll()
        private val thumbPool = Executors.newSingleThreadExecutor { r -> Thread(r, "pick-thumbs").apply { priority = Thread.MIN_PRIORITY } }
    }

    private class Item(val file: File, val isDir: Boolean, val name: String, val size: Long, val modified: Long, val count: Int)

    private val app get() = VaultApp.app
    private lateinit var list: ListView
    private lateinit var crumbs: LinearLayout
    private lateinit var crumbScroll: HorizontalScrollView
    private lateinit var empty: TextView
    private lateinit var picked: TextView
    private lateinit var moveBtn: Button
    private lateinit var copyBtn: Button

    private var roots: List<Pair<String, File>> = emptyList()
    /** The folder shown; null at the top (the list of storage places, when there is more than one). */
    private var cur: File? = null
    private var items: List<Item> = emptyList()
    /** Ticked files and folders, by path. A ticked folder brings everything in it. */
    private val chosen = LinkedHashSet<String>()
    private var vaultDir: String? = null
    private var backCallback: Any? = null
    private val adapter = Adapter()
    private val loader = Executors.newSingleThreadExecutor { r -> Thread(r, "pick-list") }
    private var gen = 0

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        // It shows what is about to be hidden: no picture of it in the recent apps, and gone when Vault locks.
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
        if (app.vault == null) { finish(); return }
        app.addLockListener(onLock)
        setContentView(R.layout.activity_import)
        val tb = findViewById<android.widget.Toolbar>(R.id.toolbar)
        setActionBar(tb)
        tb.setNavigationOnClickListener { finish() }
        findViewById<View>(R.id.root).setOnApplyWindowInsetsListener { v, insets ->
            if (Build.VERSION.SDK_INT >= 30) {
                val b = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                v.setPadding(b.left, b.top, b.right, b.bottom)
            } else {
                @Suppress("DEPRECATION")
                v.setPadding(insets.systemWindowInsetLeft, insets.systemWindowInsetTop, insets.systemWindowInsetRight, insets.systemWindowInsetBottom)
            }
            insets
        }
        actionBar?.title = "Add to " + (intent.getStringExtra(EXTRA_DEST) ?: "Vault")
        vaultDir = intent.getStringExtra(EXTRA_VAULT_DIR)?.let { runCatching { File(it).canonicalPath }.getOrNull() }
        list = findViewById(R.id.list)
        crumbs = findViewById(R.id.crumbs)
        crumbScroll = findViewById(R.id.crumbScroll)
        empty = findViewById(R.id.empty)
        picked = findViewById(R.id.picked)
        moveBtn = findViewById(R.id.moveIn)
        copyBtn = findViewById(R.id.copyIn)
        list.adapter = adapter
        list.setOnItemClickListener { _, _, pos, _ -> items.getOrNull(pos)?.let { tap(it) } }
        list.setOnItemLongClickListener { _, _, pos, _ -> items.getOrNull(pos)?.let { toggle(it) }; true }
        moveBtn.setOnClickListener { done(true) }
        copyBtn.setOnClickListener { done(false) }

        roots = roots(this)
        state?.getStringArrayList("chosen")?.let { chosen.addAll(it) }
        cur = state?.getString("cur")?.let { File(it) } ?: if (roots.size == 1) roots[0].second else null
        show(cur)
    }

    override fun onSaveInstanceState(out: Bundle) {
        super.onSaveInstanceState(out)
        out.putString("cur", cur?.path)
        out.putStringArrayList("chosen", ArrayList(chosen))
    }

    private val onLock: () -> Unit = { finish() }

    override fun onDestroy() {
        app.removeLockListener(onLock)
        super.onDestroy()
        loader.shutdownNow()
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menu.add(0, 1, 0, "Select all").setIcon(R.drawable.ic_select_all).setShowAsAction(MenuItem.SHOW_AS_ACTION_IF_ROOM)
        menu.add(0, 2, 1, "Clear selection").setShowAsAction(MenuItem.SHOW_AS_ACTION_NEVER)
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        when (item.itemId) {
            1 -> { if (cur != null && !impliedHere()) for (i in items) select(i, true); refreshChosen() }
            2 -> { chosen.clear(); refreshChosen() }
            else -> return super.onOptionsItemSelected(item)
        }
        return true
    }

    // ------------------------------------------------------------ listing

    private fun isVaultOrInside(f: File): Boolean {
        val vd = vaultDir ?: return false
        val p = runCatching { f.canonicalPath }.getOrDefault(f.path)
        return p == vd || p.startsWith("$vd/")
    }

    private fun show(dir: File?) {
        cur = dir
        val g = ++gen
        if (dir == null) {
            items = roots.map { (label, f) -> Item(f, true, label, 0, 0, -1) }
            adapter.notifyDataSetChanged()
            afterList()
            return
        }
        val atRoot = roots.any { it.second.path == dir.path }
        loader.execute {
            val kids = dir.listFiles().orEmpty()
                // Not shown: hidden files, other apps' own folder (Android), and any vault folder.
                .filter { !it.name.startsWith(".") && !(atRoot && it.name == "Android") && !isVaultOrInside(it) && !(it.isDirectory && Stores.holdsVault(it)) }
                .map { f ->
                    val d = f.isDirectory
                    Item(f, d, f.name, if (d) 0 else f.length(), f.lastModified(), if (d) (f.list()?.count { !it.startsWith(".") } ?: 0) else -1)
                }
                .sortedWith(compareBy<Item>({ !it.isDir }, { it.name.lowercase(Locale.ROOT) }))
            app.main.post {
                if (g != gen || isFinishing) return@post
                items = kids
                adapter.notifyDataSetChanged()
                list.setSelection(0)
                afterList()
            }
        }
    }

    private fun afterList() {
        empty.visibility = if (items.isEmpty()) View.VISIBLE else View.GONE
        buildCrumbs()
        refreshChosen()
        updateBack()
    }

    private fun buildCrumbs() {
        crumbs.removeAllViews()
        val d = cur
        val root = roots.firstOrNull { d != null && (d.path == it.second.path || d.path.startsWith(it.second.path + "/")) }
        if (roots.size > 1) addCrumb("Storage", null, d == null)
        if (d == null || root == null) { if (d != null) addCrumb(d.name, d, true); return }
        if (roots.size > 1) chevron()
        addCrumb(root.first, root.second, d.path == root.second.path)
        val rel = d.path.removePrefix(root.second.path).trim('/')
        if (rel.isNotEmpty()) {
            var p = root.second
            val parts = rel.split('/')
            for ((i, part) in parts.withIndex()) {
                p = File(p, part)
                chevron()
                addCrumb(part, p, i == parts.size - 1)
            }
        }
        crumbScroll.post { crumbScroll.fullScroll(View.FOCUS_RIGHT) }
    }

    private fun chevron() {
        crumbs.addView(ImageView(this).apply { setImageResource(R.drawable.ic_chevron); alpha = 0.6f }, LinearLayout.LayoutParams(dp(18), dp(18)))
    }

    private fun addCrumb(label: String, target: File?, last: Boolean) {
        val t = TextView(this).apply {
            text = label
            textSize = 14f
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), 0, dp(10), 0)
            setTextColor(getColor(if (last) R.color.primary else R.color.text2))
            if (last) typeface = Typeface.DEFAULT_BOLD
            setBackgroundResource(R.drawable.crumb_bg)
            if (!last) setOnClickListener { show(target) }
        }
        crumbs.addView(t, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(36)))
    }

    // ------------------------------------------------------------ choosing

    /** True when the folder shown is inside a ticked folder (then everything here comes along). */
    private fun impliedHere(): Boolean {
        val d = cur ?: return false
        return chosen.any { d.path == it || d.path.startsWith("$it/") }
    }

    private fun isChosen(i: Item) = i.file.path in chosen || impliedHere()

    private fun tap(i: Item) {
        if (cur == null || i.isDir) show(i.file) else toggle(i)
    }

    private fun toggle(i: Item) {
        if (cur == null || impliedHere()) return
        select(i, i.file.path !in chosen)
        refreshChosen()
    }

    private fun select(i: Item, on: Boolean) {
        val p = i.file.path
        if (on) {
            chosen.add(p)
            // A ticked folder brings everything in it: what was ticked inside is now part of it.
            if (i.isDir) chosen.removeAll { it.startsWith("$p/") }
        } else chosen.remove(p)
    }

    private fun refreshChosen() {
        adapter.notifyDataSetChanged()
        val n = chosen.size
        val folders = chosen.count { File(it).isDirectory }
        val files = n - folders
        picked.text = when {
            n == 0 -> "Tick files or folders"
            folders == 0 -> if (files == 1) "1 file" else "$files files"
            files == 0 -> if (folders == 1) "1 folder" else "$folders folders"
            else -> "${if (files == 1) "1 file" else "$files files"}, ${if (folders == 1) "1 folder" else "$folders folders"}"
        }
        moveBtn.isEnabled = n > 0
        copyBtn.isEnabled = n > 0
    }

    private fun done(move: Boolean) {
        if (chosen.isEmpty()) return
        setResult(RESULT_OK, Intent().putStringArrayListExtra(EXTRA_PATHS, ArrayList(chosen)).putExtra(EXTRA_MOVE, move))
        finish()
    }

    // ------------------------------------------------------------ back

    private fun canGoUp(): Boolean {
        val d = cur ?: return false
        return roots.size > 1 || roots.none { it.second.path == d.path }
    }

    private fun goUp() {
        val d = cur ?: return
        val atRoot = roots.any { it.second.path == d.path }
        show(if (atRoot) null else d.parentFile)
    }

    private fun updateBack() {
        if (Build.VERSION.SDK_INT < 33) return
        val want = canGoUp()
        val cb = backCallback as OnBackInvokedCallback?
        if (want && cb == null) {
            val n = OnBackInvokedCallback { goUp() }
            onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, n)
            backCallback = n
        } else if (!want && cb != null) {
            onBackInvokedDispatcher.unregisterOnBackInvokedCallback(cb)
            backCallback = null
        }
    }

    @Deprecated("Below Android 13")
    override fun onBackPressed() {
        if (canGoUp()) goUp() else @Suppress("DEPRECATION") super.onBackPressed()
    }

    // ------------------------------------------------------------ rows

    private inner class Adapter : BaseAdapter() {
        override fun getCount() = items.size
        override fun getItem(p: Int) = items[p]
        override fun getItemId(p: Int) = p.toLong()

        override fun getView(p: Int, convert: View?, parent: ViewGroup): View {
            val v = convert ?: layoutInflater.inflate(R.layout.row_pick, parent, false)
            val i = items[p]
            val icon = v.findViewById<ImageView>(R.id.icon)
            val name = v.findViewById<TextView>(R.id.name)
            val info = v.findViewById<TextView>(R.id.info)
            val check = v.findViewById<CheckBox>(R.id.check)
            name.text = i.name
            info.text = when {
                cur == null -> i.file.path
                i.isDir -> (when (i.count) { 0 -> "Empty"; 1 -> "1 item"; else -> "${i.count} items" }) + " · " + Files.date(i.modified)
                else -> "${Files.size(i.size)} · ${Files.date(i.modified)}"
            }
            val top = cur == null
            check.visibility = if (top) View.GONE else View.VISIBLE
            check.setOnCheckedChangeListener(null)
            check.isChecked = !top && isChosen(i)
            check.isEnabled = !impliedHere()
            check.setOnClickListener { toggle(i) }
            v.isActivated = !top && isChosen(i)
            val kind = if (i.isDir) Kind.FOLDER else Files.kind(i.name)
            icon.tag = i.file.path
            val cached = if (kind == Kind.IMAGE || kind == Kind.VIDEO) thumbs.get(i.file.path) else null
            if (cached != null) showThumb(icon, cached) else {
                showIcon(icon, kind)
                if (kind == Kind.IMAGE || kind == Kind.VIDEO) loadThumb(icon, i.file, kind)
            }
            return v
        }
    }

    private fun showIcon(icon: ImageView, kind: Kind) {
        icon.scaleType = ImageView.ScaleType.FIT_CENTER
        icon.setPadding(dp(10), dp(10), dp(10), dp(10))
        icon.setImageResource(kind.icon)
        icon.imageTintList = ColorStateList.valueOf(getColor(kind.color))
    }

    private fun showThumb(icon: ImageView, b: Bitmap) {
        icon.imageTintList = null
        icon.setPadding(0, 0, 0, 0)
        icon.scaleType = ImageView.ScaleType.CENTER_CROP
        icon.setImageBitmap(b)
    }

    private fun loadThumb(icon: ImageView, f: File, kind: Kind) {
        val path = f.path
        val px = dp(46)
        thumbPool.execute {
            if (icon.tag != path) return@execute
            val b = runCatching {
                if (kind == Kind.IMAGE) ThumbnailUtils.createImageThumbnail(f, Size(px, px), null)
                else ThumbnailUtils.createVideoThumbnail(f, Size(px, px), null)
            }.getOrNull() ?: return@execute
            thumbs.put(path, b)
            app.main.post { if (icon.tag == path) showThumb(icon, b) }
        }
    }
}
