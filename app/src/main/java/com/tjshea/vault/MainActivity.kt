package com.tjshea.vault

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.ActionMode
import android.view.Gravity
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.AbsListView
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.GridView
import android.widget.HorizontalScrollView
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.SearchView
import android.widget.TextView
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import com.tjshea.vault.core.Box
import com.tjshea.vault.core.BoxWork
import com.tjshea.vault.core.Boxes
import com.tjshea.vault.core.Entry
import com.tjshea.vault.core.RecoveryCode
import com.tjshea.vault.core.Vault
import com.tjshea.vault.core.isInside
import com.tjshea.vault.core.parentOf

/** The vault, shown and used like a file manager. */
class MainActivity : Activity() {
    companion object {
        private const val REQ_FILES = 11
        private const val REQ_TREE_IN = 12
        private const val REQ_TREE_OUT = 13
        private const val REQ_PICK_IN = 14
        private const val REQ_ACCESS = 15
        /** DocumentsContract.EXTRA_EXCLUDE_SELF (API 29): Vault's own storage place is never offered in its pickers. */
        const val EXCLUDE_SELF = "android.provider.extra.EXCLUDE_SELF"
        /** Files put in the vault folder this recently may still be being copied there: they wait. */
        private const val INBOX_SETTLE_MS = 60_000L
    }

    private val app get() = VaultApp.app
    private val settings get() = app.settings

    private lateinit var browser: View
    private lateinit var grid: GridView
    private lateinit var crumbs: LinearLayout
    private lateinit var crumbScroll: HorizontalScrollView
    private lateinit var empty: View
    private lateinit var emptyText: TextView
    private lateinit var pasteBar: View
    private lateinit var pasteText: TextView
    private lateinit var fab: ImageButton
    private lateinit var lockView: View
    private lateinit var pad: PinPad

    private var dir = ""
    private var query: String? = null
    private var items: List<Entry> = emptyList()
    private var searchItem: MenuItem? = null
    private var mode: ActionMode? = null
    private var clip: List<String>? = null
    private var clipMove = false
    /** True when what waits to be pasted is in an encrypted folder. */
    private var clipInBox = false
    /** What the next folder pick is for. */
    private var pendingExport: List<String>? = null
    private var pendingExportMove = false
    private var backCallback: Any? = null
    private var progress: Ui.Progress? = null

    /** The screens of encrypted folders. */
    val encrypted by lazy { EncryptedFolders(this) }
    /** While a picker is open: the folder that what is picked goes to, and the encrypted folder that is in (its number). */
    private var importDir: String? = null
    private var importBox: String? = null

    private val adapter = Adapter()
    private val onLock: () -> Unit = { showLock() }
    private val onChange: () -> Unit = { if (app.vault != null) refresh() }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        if (!app.isSetUp()) {
            startActivity(Intent(this, SetupActivity::class.java))
            finish()
            return
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        setContentView(R.layout.activity_main)
        setActionBar(findViewById(R.id.toolbar))
        // What is typed in the search stays out of the state Android saves.
        findViewById<View>(R.id.toolbar).isSaveFromParentEnabled = false

        browser = findViewById(R.id.browser)
        grid = findViewById(R.id.grid)
        crumbs = findViewById(R.id.crumbs)
        crumbScroll = findViewById(R.id.crumbScroll)
        empty = findViewById(R.id.empty)
        emptyText = findViewById(R.id.emptyText)
        pasteBar = findViewById(R.id.pasteBar)
        pasteText = findViewById(R.id.pasteText)
        fab = findViewById(R.id.fab)
        lockView = findViewById(R.id.lock)

        val root = findViewById<View>(R.id.root)
        root.setOnApplyWindowInsetsListener { v, insets ->
            if (Build.VERSION.SDK_INT >= 30) {
                val b = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                v.setPadding(b.left, b.top, b.right, b.bottom)
            } else {
                @Suppress("DEPRECATION")
                v.setPadding(insets.systemWindowInsetLeft, insets.systemWindowInsetTop, insets.systemWindowInsetRight, insets.systemWindowInsetBottom)
            }
            insets
        }

        grid.adapter = adapter
        grid.choiceMode = AbsListView.CHOICE_MODE_MULTIPLE_MODAL
        grid.setMultiChoiceModeListener(Selection())
        grid.setOnItemClickListener { _, _, pos, _ -> items.getOrNull(pos)?.let { open(it) } }
        applyView()

        fab.setOnClickListener { addMenu() }
        findViewById<Button>(R.id.emptyAddFiles).setOnClickListener { addFromTablet() }
        findViewById<Button>(R.id.emptyAddFolder).setOnClickListener { pickFiles() }
        findViewById<Button>(R.id.pasteCancel).setOnClickListener { clip = null; updatePasteBar() }
        findViewById<Button>(R.id.pasteHere).setOnClickListener { paste() }

        pad = PinPad(lockView) { pin -> tryUnlock(pin) }
        pad.forgot.setOnClickListener { Unlock.forgot(this) }

        dirSealed = state?.getString("dirSealed")
        importBox = state?.getString("importBox")
        app.addLockListener(onLock)
        app.addChangeListener(onChange)
    }

    override fun onDestroy() {
        app.removeLockListener(onLock)
        app.removeChangeListener(onChange)
        super.onDestroy()
    }

    override fun onSaveInstanceState(out: Bundle) {
        super.onSaveInstanceState(out)
        out.putString("dirSealed", dirSealed)
        out.putString("importBox", importBox)
    }

    override fun onStart() {
        super.onStart()
        if (app.vault == null) showLock() else { restoreDir(); hideLock(); refresh(); afterOpen() }
    }

    /** Each time the vault is shown open: offer faster storage access once, and hide what was put in its folder. */
    private fun afterOpen() {
        if (!offerAccess()) checkInbox()
        val held = waiting.toList()
        waiting.clear()
        for (r in held) r()
    }

    override fun onStop() {
        super.onStop()
        app.vault?.let { settings.setLastDir(it.keys, outside(it, dir)) }
    }

    /** What is remembered of [d] outside the vault: of a place in an encrypted folder only the folder that one is in. */
    private fun outside(v: Vault, d: String): String = v.boxes.over(d)?.let { parentOf(it.path) } ?: d

    /** [d], or the nearest folder above it that is there and open. */
    private fun nearest(v: Vault, d: String): String {
        var p = d
        while (p.isNotEmpty() && (!v.isDir(p) || v.boxes.over(p)?.isOpen == false)) p = parentOf(p)
        return p
    }

    /** Set when [dir] already holds where Tj was (from the saved state or the sealed setting). */
    private var dirKnown = false
    /** Where Tj is, sealed with the vault's key, for the state Android saves and gives back; and the folder it holds. */
    private var dirSealed: String? = null
    private var dirInSeal: String? = null

    private fun restoreDir() {
        if (dirKnown) return
        dirKnown = true
        app.vault?.let { v -> dir = dirSealed?.let { settings.openDir(v.keys, it) } ?: settings.lastDir(v.keys) }
    }

    // ------------------------------------------------------------ lock

    private fun showLock() {
        Ui.closeDialogs(this)
        mode?.finish()
        searchItem?.collapseActionView()
        lockView.visibility = View.VISIBLE
        browser.visibility = View.INVISIBLE
        fab.visibility = View.GONE
        pad.clear()
        pad.busy = false
        pad.title.text = "Enter your PIN"
        pad.msg.text = ""
        items = emptyList()
        grid.adapter = adapter // set again: the rows kept for scrolling still hold names and pictures
        crumbs.removeAllViews()
        // Of what is in an encrypted folder nothing is kept here either.
        shownBox?.let { dir = parentOf(it.path) }
        shownBox = null
        if (clipInBox) { clip = null; clipInBox = false }
        actionBar?.title = getString(R.string.app_name)
        actionBar?.subtitle = null
        updateBack()
    }

    private fun hideLock() {
        lockView.visibility = View.GONE
        browser.visibility = View.VISIBLE
        fab.visibility = View.VISIBLE
    }

    private fun tryUnlock(pin: String) {
        pad.busy = true
        pad.msg.text = "Opening…"
        Unlock.withPin(pin) { err ->
            pad.busy = false
            pad.clear()
            if (err == null) {
                pad.msg.text = ""
                hideLock()
                restoreDir()
                app.vault?.let { v -> if (!v.isDir(dir)) dir = if (v.boxes.over(dir) != null) nearest(v, dir) else "" }
                refresh()
                app.vault?.let { v ->
                    if (v.unreadable > 0) toast("${v.unreadable} stored files could not be read")
                    if (v.boxes.orphans > 0) toast("${v.boxes.orphans} encrypted files have lost the key of their folder. See Settings, About this vault.")
                }
                afterOpen()
            } else {
                pad.msg.text = err
                pad.shake()
            }
        }
    }

    // ------------------------------------------------------------ listing

    internal fun refresh() {
        val v = app.vault ?: return
        dir = nearest(v, dir)
        val inBox = v.boxes.over(dir)
        val ready = inBox == null || v.boxes.ready(inBox)
        if (dirKnown && outside(v, dir) != dirInSeal) { dirInSeal = outside(v, dir); dirSealed = settings.sealDir(v.keys, dirInSeal!!) }
        if (inBox !== shownBox || ready != shownReady) { shownBox = inBox; shownReady = ready; if (query == null) invalidateOptionsMenu() }
        val q = query
        val before = items.map { it.path }
        items = if (!q.isNullOrBlank()) Files.sorted(v.search(q), settings.sort) else Files.sorted(v.children(dir), settings.sort)
        // The selection is kept by position: when the list itself changed, it would point at other files. Drop it.
        if (mode != null && items.map { it.path } != before) mode?.finish()
        adapter.notifyDataSetChanged()
        val name = if (!q.isNullOrBlank()) "Search" else if (dir.isEmpty()) getString(R.string.app_name) else dir.substringAfterLast('/')
        actionBar?.title = name
        actionBar?.subtitle = when (items.size) { 0 -> null; 1 -> "1 item"; else -> "${items.size} items" }
        empty.visibility = if (items.isEmpty()) View.VISIBLE else View.GONE
        emptyText.text = when {
            !q.isNullOrBlank() -> "Nothing matches \"$q\"" + if (v.boxes.list().any { !it.isOpen }) "\n\nLocked encrypted folders are not searched." else ""
            dir.isEmpty() && Stores.sharedFolder(settings.treeUri) -> "Your vault is empty\n\nAdd files and whole folders here."
            dir.isEmpty() -> "Your vault is empty\n\nAdd files and whole folders here, or move them with File Manager+ into the folder \"${v.store.label}\": Vault hides them when you open it."
            else -> "This folder is empty"
        }
        findViewById<View>(R.id.emptyActions).visibility = if (q.isNullOrBlank()) View.VISIBLE else View.GONE
        buildCrumbs(q)
        updatePasteBar()
        updateBack()
    }

    private fun buildCrumbs(q: String?) {
        crumbs.removeAllViews()
        if (!q.isNullOrBlank()) { addCrumb("Results in the whole vault" + if (app.vault?.boxes?.list()?.any { !it.isOpen } == true) ", without locked folders" else "", null, true); return }
        addCrumb(getString(R.string.root_title), "", dir.isEmpty())
        if (dir.isNotEmpty()) {
            val parts = dir.split('/')
            for (i in parts.indices) {
                crumbs.addView(ImageView(this).apply {
                    setImageResource(R.drawable.ic_chevron)
                    alpha = 0.6f
                }, LinearLayout.LayoutParams(dp(18), dp(18)))
                addCrumb(parts[i], parts.subList(0, i + 1).joinToString("/"), i == parts.size - 1)
            }
        }
        crumbScroll.post { crumbScroll.fullScroll(View.FOCUS_RIGHT) }
    }

    private fun addCrumb(label: String, path: String?, last: Boolean) {
        val t = TextView(this).apply {
            text = label
            textSize = 14f
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), 0, dp(10), 0)
            setTextColor(getColor(if (last) R.color.primary else R.color.text2))
            if (last) typeface = Typeface.DEFAULT_BOLD
            setBackgroundResource(R.drawable.crumb_bg)
            if (path != null && !last) setOnClickListener { go(path) }
        }
        crumbs.addView(t, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(36)))
    }

    /** The encrypted folder that is shown, or that the shown folder is in; the menu follows it. */
    private var shownBox: Box? = null
    private var shownReady = true

    /** [b] was locked: nothing of it stays on the screen or waiting to be pasted. */
    internal fun boxLocked(b: Box) {
        if (clip?.any { it != b.path && isInside(it, b.path) } == true) clip = null
        mode?.finish()
        app.vault?.let { dir = nearest(it, dir) }
        grid.adapter = adapter // set again: the rows kept for scrolling still hold names and pictures
        refresh()
    }

    internal fun go(path: String) {
        mode?.finish()
        if (query != null) searchItem?.collapseActionView()
        dir = path
        refresh()
        grid.setSelection(0)
    }

    private fun applyView() {
        if (settings.grid) {
            grid.numColumns = GridView.AUTO_FIT
            grid.columnWidth = dp(124)
        } else {
            grid.numColumns = 1
        }
        grid.adapter = adapter
    }

    private inner class Adapter : BaseAdapter() {
        override fun getCount() = items.size
        override fun getItem(p: Int) = items[p]
        override fun getItemId(p: Int) = p.toLong()
        override fun getViewTypeCount() = 2
        override fun getItemViewType(p: Int) = if (settings.grid) 1 else 0
        override fun hasStableIds() = false

        override fun getView(p: Int, convert: View?, parent: ViewGroup): View {
            val isGrid = settings.grid
            val v = convert ?: layoutInflater.inflate(if (isGrid) R.layout.cell_grid else R.layout.row_list, parent, false)
            val icon = v.findViewById<ImageView>(R.id.icon)
            val name = v.findViewById<TextView>(R.id.name)
            val info = v.findViewById<TextView>(R.id.info)
            val e = items[p]
            name.text = e.name
            val where = if (query != null && e.parent.isNotEmpty()) " · in ${e.parent.substringAfterLast('/')}" else ""
            val box = e.box?.takeIf { e.isBox }
            info.text = if (box != null) encrypted.about(app.vault ?: return v, box) + where else if (e.isDir) {
                val n = app.vault?.children(e.path)?.size ?: 0
                (when (n) { 0 -> "Empty"; 1 -> "1 item"; else -> "$n items" }) + where
            } else if (isGrid) Files.size(e.size) else "${Files.size(e.size)} · ${Files.date(e.modified)}$where"
            val kind = Files.kind(e)
            Thumbs.load(e, icon) {
                icon.scaleType = ImageView.ScaleType.FIT_CENTER
                val pad = if (isGrid) dp(26) else dp(10)
                icon.setPadding(pad, pad, pad, pad)
                icon.setImageResource(if (box == null) kind.icon else if (box.isOpen) R.drawable.ic_folder_unlocked else R.drawable.ic_folder_locked)
                icon.imageTintList = ColorStateList.valueOf(getColor(kind.color))
            }
            return v
        }
    }

    // ------------------------------------------------------------ open

    private fun open(e: Entry) {
        if (e.isBox) { encrypted.open(e.box!!) { go(e.box.path) }; return }
        if (e.isDir) { go(e.path); return }
        DefaultApps.open(this, e, items.filter { !it.isDir }.map { it.path })
    }

    // ------------------------------------------------------------ menus

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.main, menu)
        val s = menu.findItem(R.id.m_search)
        searchItem = s
        val sv = s.actionView as SearchView
        sv.queryHint = "Search the vault"
        sv.imeOptions = sv.imeOptions or android.view.inputmethod.EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
        sv.setOnQueryTextListener(object : SearchView.OnQueryTextListener {
            override fun onQueryTextSubmit(q: String): Boolean { sv.clearFocus(); return true }
            override fun onQueryTextChange(q: String): Boolean {
                if (query != null) { query = q; refresh() }
                return true
            }
        })
        s.setOnActionExpandListener(object : MenuItem.OnActionExpandListener {
            override fun onMenuItemActionExpand(item: MenuItem): Boolean { query = ""; refresh(); return true }
            override fun onMenuItemActionCollapse(item: MenuItem): Boolean { query = null; refresh(); return true }
        })
        return true
    }

    override fun onPrepareOptionsMenu(menu: Menu): Boolean {
        val g = settings.grid
        menu.findItem(R.id.m_view)?.apply {
            setIcon(if (g) R.drawable.ic_list else R.drawable.ic_grid)
            title = if (g) "List view" else "Grid view"
        }
        val b = shownBox?.takeIf { it.isOpen }
        menu.findItem(R.id.m_box_lock)?.isVisible = b != null
        menu.findItem(R.id.m_box_finish)?.apply {
            isVisible = b != null && app.vault?.boxes?.ready(b) == false
            title = if (b?.turningOff == true) "Finish turning encryption off" else "Finish encrypting"
        }
        return super.onPrepareOptionsMenu(menu)
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        if (app.vault == null) return true
        when (item.itemId) {
            R.id.m_view -> { settings.grid = !settings.grid; applyView(); invalidateOptionsMenu(); refresh() }
            R.id.m_sort -> sortDialog()
            R.id.m_new_folder -> newFolder()
            R.id.m_box_lock -> shownBox?.let { encrypted.lock(it) }
            R.id.m_box_finish -> shownBox?.let { encrypted.goOn(it) }
            R.id.m_select_all -> { for (i in items.indices) grid.setItemChecked(i, true) }
            R.id.m_export_all -> exportAsk(app.vault!!.children("").map { it.path }, everything = true)
            R.id.m_settings -> settingsDialog()
            R.id.m_lock -> app.lock()
            else -> return super.onOptionsItemSelected(item)
        }
        return true
    }

    private fun sortDialog() {
        val names = arrayOf("Name (A to Z)", "Name (Z to A)", "Newest first", "Oldest first", "Largest first", "Smallest first", "Type")
        Ui.dialog(this).setTitle("Sort by").setSingleChoiceItems(names, settings.sort) { d, which ->
            settings.sort = which
            d.dismiss()
            refresh()
        }.show()
    }

    private fun newFolder() {
        val into = shownBox
        Ui.input(this, "New folder", hint = "Folder name", okText = "Create") { name ->
            if (name.isEmpty()) return@input
            val v = app.vault ?: return@input
            val d = dir
            app.io.execute {
                val r = runCatching { v.mkdir(d, name, into) }
                app.main.post { r.exceptionOrNull()?.let { toast(it.message ?: "Could not make the folder") }; refresh() }
            }
        }
    }

    private fun addMenu() {
        val pm = PopupMenu(this, fab)
        pm.menu.add(0, 1, 0, "Add files and folders")
        pm.menu.add(0, 2, 1, "Add from another app")
        if (!Stores.hasFileAccess(this)) pm.menu.add(0, 4, 2, "Add a folder")
        pm.menu.add(0, 3, 3, "New folder")
        if (app.vault?.boxes?.over(dir) == null) pm.menu.add(0, 5, 4, "New encrypted folder")
        pm.setOnMenuItemClickListener {
            when (it.itemId) {
                1 -> addFromTablet()
                2 -> pickFiles()
                3 -> newFolder()
                4 -> pickTree(REQ_TREE_IN)
                5 -> encrypted.create(dir)
            }
            true
        }
        pm.show()
    }

    /** Vault's own picker of the tablet's files and folders (needs storage access; asks for it first). */
    private fun addFromTablet() {
        if (!Stores.hasFileAccess(this)) {
            Ui.dialog(this).setTitle("Allow access to your files?")
                .setMessage("To add whole folders, and to move files in instantly instead of copying them, Vault needs access to the tablet's files. Your files stay hidden just as before.")
                .setPositiveButton("Allow") { _, _ -> requestAccess() }
                .setNeutralButton("Use another app") { _, _ -> pickFiles() }
                .setNegativeButton("Cancel", null)
                .show()
            return
        }
        val vaultDir = (app.vault?.store as? com.tjshea.vault.core.FileBlobStore)?.dir?.path ?: settings.treeUri?.let { Stores.pathOf(it)?.path }
        app.externalLaunch = false
        goingTo()
        // Android keeps this title: of a place in an encrypted folder only that one's own name.
        val name = app.vault?.boxes?.over(dir)?.name ?: dir.substringAfterLast('/')
        startActivityForResult(ImportActivity.intent(this, name.ifEmpty { "Vault" }, vaultDir), REQ_PICK_IN)
    }

    private fun pickFiles() {
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*").putExtra(EXCLUDE_SELF, true)
            .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
        startPicker(i, REQ_FILES)
    }

    private fun pickTree(req: Int) {
        startPicker(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).putExtra(EXCLUDE_SELF, true), req)
    }

    /** Notes where what is about to be picked goes. */
    private fun goingTo() {
        importDir = dir
        importBox = (shownBox ?: app.vault?.boxes?.over(dir))?.id // as the screen shows it: a folder above may just have got another name
    }

    /**
     * Runs [then] with the folder that what was picked goes to, and the encrypted one that is or holds it. When that was locked
     * meanwhile, its password is asked first: what was meant for it never lands in a normal folder.
     */
    private fun into(then: (String, Box?) -> Unit) {
        val v = app.vault ?: return
        val id = importBox
        val d = importDir
        importBox = null
        importDir = null
        if (id == null) { then(dir, v.boxes.over(dir)); return }
        val b = v.boxes.list().firstOrNull { it.id == id }
        if (b == null) { toast("That encrypted folder is gone, so nothing was added"); return }
        encrypted.open(b, "What you picked goes into this folder.", { toast("Nothing was added") }) {
            then(d?.takeIf { v.isDir(it) && v.boxes.over(it) === b } ?: b.path, b)
        }
    }

    private fun startPicker(i: Intent, req: Int) {
        if (req != REQ_TREE_OUT) goingTo()
        app.externalLaunch = true
        try { startActivityForResult(i, req) } catch (e: ActivityNotFoundException) { app.externalLaunch = false; toast("The file picker is not available") }
    }

    @Deprecated("Framework activity result")
    override fun onActivityResult(req: Int, res: Int, data: Intent?) {
        super.onActivityResult(req, res, data)
        if (req == REQ_ACCESS) { app.externalLaunch = false; accessAnswered(); return }
        if (res != RESULT_OK || data == null) { pendingExport = null; return }
        // Vault locked while the picker was open: what was picked waits for the PIN, and is asked about then.
        if (app.vault == null) { waiting.add { onActivityResult(req, res, data) }; return }
        when (req) {
            REQ_PICK_IN -> {
                val paths = data.getStringArrayListExtra(ImportActivity.EXTRA_PATHS).orEmpty().map { java.io.File(it) }
                val move = data.getBooleanExtra(ImportActivity.EXTRA_MOVE, true)
                if (paths.isEmpty()) return
                into { target, box ->
                    runJob(if (move) "Moving into Vault" else "Copying into Vault", if (move) "Moved into Vault" else "Copied into Vault", listOfNotNull(box)) { v, job ->
                        job.into = box
                        val t = transfers(v)
                        try { t.importPaths(paths, target, move, job) } finally { Stores.forget(this, t.movedPaths) }
                    }
                }
            }
            REQ_FILES -> {
                val uris = ArrayList<Uri>()
                data.clipData?.let { c -> for (i in 0 until c.itemCount) uris.add(c.getItemAt(i).uri) }
                if (uris.isEmpty()) data.data?.let { uris.add(it) }
                if (uris.isNotEmpty()) importAsk(uris.size.let { if (it == 1) "1 file" else "$it files" }) { move, target, box ->
                    runJob("Moving into Vault", if (move) "Moved into Vault" else "Copied into Vault", listOfNotNull(box)) { v, job ->
                        job.into = box
                        val t = transfers(v)
                        try { t.importUris(uris, target, move, job) } finally { Stores.forget(this, t.movedPaths) }
                    }
                }
            }
            REQ_TREE_IN -> {
                val tree = data.data ?: return
                importAsk("this folder and everything in it") { move, target, box ->
                    runJob("Moving into Vault", if (move) "Moved into Vault" else "Copied into Vault", listOfNotNull(box)) { v, job ->
                        job.into = box
                        val t = transfers(v)
                        try { t.importTree(tree, target, move, job) } finally { Stores.forget(this, t.movedPaths) }
                    }
                }
            }
            REQ_TREE_OUT -> {
                val tree = data.data ?: return
                val paths = pendingExport ?: return
                val move = pendingExportMove
                pendingExport = null
                exportTo(tree, paths, move)
            }
        }
    }

    /** Writes [paths] into the folder [tree]. Files of an encrypted folder that was locked while [tree] was picked wait for its password. */
    private fun exportTo(tree: Uri, paths: List<String>, move: Boolean) {
        val v = app.vault ?: return
        val shut = paths.firstNotNullOfOrNull { p -> v.boxes.over(p)?.takeIf { !it.isOpen && it.path != p } }
        if (shut != null) { encrypted.open(shut, "To take its files out of Vault.") { exportTo(tree, paths, move) }; return }
        runJob(if (move) "Moving out of Vault" else "Saving copies", if (move) "Moved out of Vault" else "Copies saved", boxesOf(*paths.toTypedArray())) { vv, job ->
            val parts = Traces.Parts(applicationContext, tree, settings.treeUri)
            try { transfers(vv).export(paths, tree, move, job, parts) } finally { parts.close() }
        }
    }

    private fun transfers(v: Vault) = Transfers(contentResolver, v, settings.treeUri, Stores.hasFileAccess(this))

    // ------------------------------------------------------------ storage access and the vault folder's inbox

    /** Asks once for direct storage access when it would make this vault faster. True when it asked. */
    private fun offerAccess(): Boolean {
        if (settings.askedAccess || Stores.hasFileAccess(this) || !Stores.couldBeFaster(settings.treeUri)) return false
        // Asked once: noted when Tj answers, since the question goes away when Vault locks.
        if (accessAsk?.isShowing == true) return true
        accessAsk = Ui.dialog(this).setTitle("Make Vault faster?")
            .setMessage("Let Vault use the tablet's files directly. Then you can add whole folders at once, files move in instantly instead of being copied, and everything opens faster.\n\nYour files stay hidden and scrambled as before.")
            .setPositiveButton("Allow") { _, _ -> settings.askedAccess = true; requestAccess() }
            .setNegativeButton("Not now") { _, _ -> settings.askedAccess = true; checkInbox() }
            .setOnCancelListener { settings.askedAccess = true; checkInbox() }
            .show()
        return true
    }

    private var accessAsk: android.app.AlertDialog? = null

    private fun requestAccess() {
        app.externalLaunch = true
        if (Build.VERSION.SDK_INT >= 30) {
            val i = Intent(android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName"))
            try { startActivityForResult(i, REQ_ACCESS) } catch (e: ActivityNotFoundException) { app.externalLaunch = false; toast("Allow file access for Vault in the tablet's settings") }
        } else {
            requestPermissions(arrayOf(android.Manifest.permission.READ_EXTERNAL_STORAGE, android.Manifest.permission.WRITE_EXTERNAL_STORAGE), REQ_ACCESS)
        }
    }

    override fun onRequestPermissionsResult(req: Int, perms: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(req, perms, results)
        if (req != REQ_ACCESS) return
        app.externalLaunch = false
        accessAnswered()
    }

    private fun accessAnswered() {
        if (!Stores.hasFileAccess(this)) { checkInbox(); return }
        app.io.execute {
            val ok = app.useFastestStore()
            app.main.post {
                if (ok) toast("Vault is now using faster storage access")
                refresh()
                checkInbox()
            }
        }
    }

    /**
     * Hides what Tj put straight into the vault folder (with File Manager+: Move or Copy, then Paste there):
     * files and whole folders go into the top of the vault, keeping their folders. Something still being copied
     * there waits, and is looked at again shortly (a few times). The first time, Tj is asked.
     */
    private fun checkInbox(again: Int = 0) {
        val v = app.vault ?: return
        if (inboxBusy || progress != null) return
        // A storage root, DCIM, Download...: what other apps put there is not Tj's to hide. Never swept.
        if (Stores.sharedFolder(settings.treeUri)) return
        inboxBusy = true
        app.io.execute {
            val items = runCatching { v.store.inbox() }.getOrDefault(emptyList())
            app.main.post {
                inboxBusy = false
                if (items.isEmpty() || app.vault !== v || isFinishing) return@post
                if (!settings.inboxOk) { askInbox(items); return@post }
                takeInbox(v, items, again)
            }
        }
    }

    private fun askInbox(items: List<com.tjshea.vault.core.InboxItem>) {
        val files = items.count { !it.isDir }
        val tops = items.filter { '/' !in it.rel }.take(6).joinToString("\n") { "• " + it.name }
        Ui.dialog(this).setTitle("Hide what is in the vault folder?")
            .setMessage("${if (files == 1) "1 file is" else "$files files are"} in the folder \"${app.vault?.store?.label}\" but not hidden yet:\n$tops\n\nVault can hide them now, and from now on hide anything you move into that folder with File Manager+ each time it opens.")
            .setPositiveButton("Hide them") { _, _ -> settings.inboxOk = true; checkInbox() }
            .setNegativeButton("Not now", null)
            .show()
    }

    private fun takeInbox(v: Vault, items: List<com.tjshea.vault.core.InboxItem>, again: Int) {
        val files = items.count { !it.isDir }
        var waiting = 0
        val base = (v.store as? com.tjshea.vault.core.FileBlobStore)?.dir
        runJob("Hiding new files", "Hidden in Vault", after = {
            if (base != null) Stores.forget(this, items.filter { !it.isDir }.map { java.io.File(base, it.rel).path })
            if (waiting > 0 && again < 5) app.main.postDelayed({ if (app.vault === v && !isFinishing) checkInbox(again + 1) }, INBOX_SETTLE_MS)
        }) { vv, job ->
            job.totalItems = files
            job.totalBytes = items.filter { !it.isDir }.sumOf { it.length }
            val r = vv.takeInbox("", System.currentTimeMillis() - INBOX_SETTLE_MS, { n -> job.current = n; job.doneItems++ }, { job.cancelled })
            job.doneItems = r.files + r.failed.size
            job.doneBytes = job.totalBytes
            job.failed.addAll(r.failed)
            waiting = r.waiting
        }
    }

    private var inboxBusy = false

    private fun importAsk(what: String, go: (Boolean, String, Box?) -> Unit) = into { target, box ->
        Ui.dialog(this).setTitle("Move into Vault?")
            .setMessage("Move $what into ${if (target.isEmpty()) "Vault" else target.substringAfterLast('/')}? Each original is removed only after its copy in the vault is checked.")
            .setPositiveButton("Move") { _, _ -> go(true, target, box) }
            .setNeutralButton("Copy, keep originals") { _, _ -> go(false, target, box) }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /** The open encrypted folders that work on [paths] reads from or writes to. */
    private fun boxesOf(vararg paths: String): List<Box> {
        val v = app.vault ?: return emptyList()
        return paths.flatMap { p -> listOfNotNull(v.boxes.over(p)) + v.boxes.under(p) }.filter { it.isOpen }.distinct()
    }

    private fun exportAsk(paths: List<String>, everything: Boolean = false) {
        if (paths.isEmpty()) { toast("The vault is empty"); return }
        val v = app.vault ?: return
        val what = if (everything) "everything" else if (paths.size == 1) "\"${paths[0].substringAfterLast('/')}\"" else "${paths.size} items"
        val shut = paths.flatMap { v.boxes.under(it) }.filter { !it.isOpen }
        // A locked folder alone: open it first. Among other things it is left where it is, and said so.
        if (paths.size == 1 && shut.any { it.path == paths[0] }) { encrypted.open(shut[0], "To move it out of Vault.") { exportAsk(paths) }; return }
        val more = (if (boxesOf(*paths.toTypedArray()).isNotEmpty()) "\n\nFiles from an encrypted folder are no longer encrypted there." else "") +
            if (shut.isNotEmpty()) "\n\nLocked encrypted folders stay in the vault: ${shut.joinToString { "\"${it.name}\"" }}. Open them first to take them along." else ""
        Ui.dialog(this).setTitle("Move out of Vault")
            .setMessage("Pick a folder for $what. Files are written back as normal files, checked, and only then removed from the vault (or kept, if you save copies).$more")
            .setPositiveButton("Move out") { _, _ -> pendingExport = paths; pendingExportMove = true; pickTree(REQ_TREE_OUT) }
            .setNeutralButton("Save copies") { _, _ -> pendingExport = paths; pendingExportMove = false; pickTree(REQ_TREE_OUT) }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // ------------------------------------------------------------ jobs

    /** Runs a long job with a progress dialog and the screen kept on, then says how it went. */
    internal fun runJob(title: String, doneWord: String, boxes: List<Box> = emptyList(), after: () -> Unit = {}, work: (Vault, Job) -> Unit) {
        val v = app.vault ?: return
        val job = Job(title)
        job.touched.addAll(boxes)
        app.running.add(job)
        val p = Ui.Progress(this, title) { job.cancelled = true }
        progress = p
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        var error: Throwable? = null
        var finished = false
        val tick = object : Runnable {
            override fun run() {
                if (finished) return
                p.text.text = job.current.ifEmpty { "Getting ready…" }
                if (job.totalItems > 0) p.sub.text = "${minOf(job.doneItems + 1, job.totalItems)} of ${job.totalItems} · ${Files.size(job.doneBytes)} of ${Files.size(job.totalBytes)}"
                if (job.totalBytes > 0) {
                    p.bar.isIndeterminate = false
                    p.bar.progress = (job.doneBytes * 1000 / job.totalBytes).toInt().coerceIn(0, 1000)
                }
                app.main.postDelayed(this, 250)
            }
        }
        app.main.post(tick)
        app.jobs.execute {
            try { work(v, job) } catch (t: Throwable) { error = t }
            app.running.remove(job)
            app.main.post {
                finished = true
                after()
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                runCatching { p.dialog.dismiss() }
                progress = null
                refresh()
                report(job, doneWord, error)
            }
        }
    }

    private fun report(job: Job, doneWord: String, error: Throwable?) {
        if (isFinishing) return
        val ok = job.doneItems - job.failed.size
        val head = "$doneWord: ${if (ok == 1) "1 file" else "$ok files"}"
        if (saying(job, error).isEmpty()) { toast(head); return }
        val show = { Ui.message(this, head, saying(job, error).joinToString("\n\n")); Unit }
        // Vault locked meanwhile: the names wait for the PIN too.
        if (app.vault == null) waiting.add(show) else show()
    }

    /** What there is to say about a job that ended. Asked for when it is shown: a folder locked by then has its files' names left out. */
    private fun saying(job: Job, error: Throwable?): List<String> {
        val lines = ArrayList<String>()
        if (job.touched.any { !it.isOpen && !it.gone }) {
            if (error != null) lines.add("Something went wrong")
            if (job.cancelled) lines.add("Stopped, because the encrypted folder was locked. What was finished stays done; nothing is half-moved.")
            if (job.stoppedForSpace) lines.add("Stopped because the storage is full. Nothing was lost.")
            if (job.kept.isNotEmpty()) lines.add("${job.kept.size} of the originals could not be removed, so delete them yourself.")
            if (job.failed.isNotEmpty()) lines.add("Not done: ${job.failed.size}")
            return lines + job.notes
        }
        if (error != null) lines.add(error.message ?: "Something went wrong")
        if (job.cancelled) lines.add("Stopped. What was finished stays done; nothing is half-moved.")
        if (job.stoppedForSpace) lines.add("Stopped because the storage is full. Free some space and try again; nothing was lost.")
        if (job.kept.isNotEmpty()) lines.add("These are safely in the vault, but their originals could not be removed, so delete them yourself:\n" + job.kept.take(15).joinToString("\n") { "• $it" } + if (job.kept.size > 15) "\n…and ${job.kept.size - 15} more" else "")
        if (job.failed.isNotEmpty()) lines.add("Not done:\n" + job.failed.take(15).joinToString("\n") { "• $it" } + if (job.failed.size > 15) "\n…and ${job.failed.size - 15} more" else "")
        return lines + job.notes
    }

    /** What has to wait for the PIN: reports of long jobs that ended after Vault locked, and what was picked meanwhile. In memory only. */
    private val waiting = ArrayList<() -> Unit>()

    // ------------------------------------------------------------ selection

    private fun selected(): List<Entry> {
        val out = ArrayList<Entry>()
        val c = grid.checkedItemPositions ?: return out
        for (i in 0 until c.size()) if (c.valueAt(i)) items.getOrNull(c.keyAt(i))?.let { out.add(it) }
        return out
    }

    private inner class Selection : AbsListView.MultiChoiceModeListener {
        override fun onCreateActionMode(m: ActionMode, menu: Menu): Boolean {
            mode = m
            m.menuInflater.inflate(R.menu.selection, menu)
            fab.visibility = View.GONE
            return true
        }
        override fun onPrepareActionMode(m: ActionMode, menu: Menu): Boolean {
            val one = grid.checkedItemCount == 1
            menu.findItem(R.id.s_rename).isVisible = one
            menu.findItem(R.id.s_info).isVisible = one
            val sel = if (one) selected().firstOrNull() else null
            menu.findItem(R.id.s_open_with).isVisible = sel?.isDir == false
            val v = app.vault
            val box = sel?.box?.takeIf { sel.isBox }
            menu.findItem(R.id.s_encrypt).isVisible = v != null && sel != null && sel.isDir && v.boxes.over(sel.path) == null
            menu.findItem(R.id.s_box_lock).isVisible = box?.isOpen == true
            menu.findItem(R.id.s_box_password).isVisible = box != null
            menu.findItem(R.id.s_box_off).isVisible = box != null
            return true
        }
        override fun onItemCheckedStateChanged(m: ActionMode, position: Int, id: Long, checked: Boolean) {
            m.title = "${grid.checkedItemCount} selected"
            m.invalidate()
        }
        override fun onActionItemClicked(m: ActionMode, item: MenuItem): Boolean {
            val sel = selected()
            if (sel.isEmpty()) return true
            when (item.itemId) {
                R.id.s_all -> { for (i in items.indices) grid.setItemChecked(i, true); return true }
                R.id.s_copy, R.id.s_move -> {
                    clip = sel.map { it.path }
                    clipMove = item.itemId == R.id.s_move
                    clipInBox = sel.any { e -> !e.isBox && app.vault?.boxes?.over(e.path) != null }
                    updatePasteBar()
                }
                R.id.s_delete -> deleteAsk(sel)
                R.id.s_rename -> rename(sel[0])
                R.id.s_export -> exportAsk(sel.map { it.path })
                R.id.s_open_with -> DefaultApps.ask(this@MainActivity, sel[0])
                R.id.s_encrypt -> encryptAsk(sel[0])
                R.id.s_box_lock -> sel[0].box?.let { encrypted.lock(it) }
                R.id.s_box_password -> sel[0].box?.let { encrypted.changePassword(it) }
                R.id.s_box_off -> sel[0].box?.let { encrypted.turnOff(it) }
                R.id.s_info -> info(sel[0])
            }
            m.finish()
            return true
        }
        override fun onDestroyActionMode(m: ActionMode) {
            mode = null
            if (app.vault != null) fab.visibility = View.VISIBLE
        }
    }

    private fun updatePasteBar() {
        val c = clip
        if (c == null || app.vault == null || query != null) { pasteBar.visibility = View.GONE; return }
        pasteBar.visibility = View.VISIBLE
        val n = if (c.size == 1) "1 item" else "${c.size} items"
        val blocked = clipMove && c.any { it == dir || isInside(dir, it) }
        pasteText.text = if (blocked) "A folder cannot go inside itself" else "${if (clipMove) "Move" else "Copy"} $n here"
        findViewById<Button>(R.id.pasteHere).isEnabled = !blocked
    }

    private fun encryptAsk(e: Entry) {
        val v = app.vault ?: return
        val in1 = v.boxes.under(e.path).firstOrNull()
        if (in1 != null) Ui.message(this, "Not possible", "\"${e.name}\" holds the encrypted folder \"${in1.name}\". An encrypted folder can't be inside another one, so move that one out first.")
        else encrypted.encrypt(e)
    }

    private fun paste() {
        val c = clip ?: return
        val move = clipMove
        val target = dir
        val v = app.vault ?: return
        val leaving = v.crossesBox(c, target) && c.any { v.boxes.at(it) == null && v.boxes.over(it) != null }
        if (leaving && v.boxes.over(target) == null) {
            Ui.confirm(this, if (move) "Move out of the encrypted folder?" else "Copy out of the encrypted folder?",
                "These files will no longer be protected by the folder's password${if (move) "" else " where the copies are"}.", if (move) "Move" else "Copy") { paste(c, move, target) }
        } else paste(c, move, target)
    }

    private fun paste(c: List<String>, move: Boolean, target: String) {
        clip = null
        updatePasteBar()
        runJob(if (move) "Moving" else "Copying", if (move) "Moved" else "Copied", boxesOf(target, *c.toTypedArray())) { v, job ->
            // Over the border of an encrypted folder every file is written anew, also when it is moved.
            val anew = !move || v.crossesBox(c, target)
            job.totalItems = c.size
            job.totalBytes = if (!anew) 0 else c.sumOf { p -> v.entry(p)?.let { e -> if (e.isDir) v.descendants(e.path).sumOf { it.size } else e.size } ?: 0L }
            job.current = if (c.size == 1) c[0].substringAfterLast('/') else "${c.size} items"
            var begun = 0
            try {
                if (move) job.doneItems = v.move(c, target, BoxWork({ n -> job.current = n; begun++ }, { n -> job.add(n) }, { job.cancelled }))
                else job.doneItems = v.copy(c, target, { n -> job.add(n) }, { job.cancelled })
            } catch (e: Throwable) {
                job.doneItems = maxOf(0, begun - 1) // the files that went before the one it ended at
                if (e is com.tjshea.vault.core.CancelledException) job.cancelled = true else throw e
            }
        }
    }

    private fun deleteAsk(sel: List<Entry>) {
        val vv = app.vault ?: return
        val boxes = sel.flatMap { vv.boxes.under(it.path) }.distinct()
        if (boxes.isNotEmpty()) { deleteBoxesAsk(vv, sel, boxes); return }
        val what = if (sel.size == 1) "\"${sel[0].name}\"" else "${sel.size} items"
        val folders = sel.any { it.isDir }
        val names = if (sel.size == 1) "" else sel.take(8).joinToString("\n") { "• " + it.name + if (it.isDir) "/" else "" } +
            (if (sel.size > 8) "\n…and ${sel.size - 8} more" else "") + "\n\n"
        Ui.confirm(this, "Delete $what?", "${names}This removes ${if (folders) "them and everything inside" else if (sel.size == 1) "it" else "them"} for good. There is no bin.", "Delete", danger = true) {
            val v = app.vault ?: return@confirm
            app.io.execute {
                val r = runCatching { v.delete(sel.map { it.path }) }
                app.main.post { r.exceptionOrNull()?.let { toast(it.message ?: "Could not delete") }; refresh() }
            }
        }
    }

    /** Deleting an encrypted folder, or something that holds one: possible without its password, so it is said in full. */
    private fun deleteBoxesAsk(v: Vault, sel: List<Entry>, boxes: List<Box>) {
        val list = boxes.joinToString("\n") { b -> val (n, size) = v.boxes.stored(b); "• \"${b.name}\", ${if (b.isOpen) "open" else "locked"}: ${if (n == 1) "1 stored file" else "$n stored files"}, ${Files.size(size)}" }
        val others = sel.filter { e -> boxes.none { it.path == e.path } }
        // What was not encrypted yet is a normal file and stays one (Boxes.delete), unless the folder above goes too.
        val stay = boxes.filter { b -> sel.any { it.path == b.path } }.sumOf { v.boxes.unfinished(it) }
        val but = if (stay == 0) "" else "\n\n${if (stay == 1) "1 file was not encrypted yet. It stays in the vault as a normal file." else "$stay files were not encrypted yet. They stay in the vault as normal files."}"
        val more = if (others.isEmpty()) "" else "\n\nAlso deleted: " + others.take(8).joinToString { "\"${it.name}\"" } + if (others.size > 8) " and ${others.size - 8} more" else ""
        Ui.confirm(this, if (boxes.size == 1) "Delete an encrypted folder?" else "Delete ${boxes.size} encrypted folders?",
            "$list$more\n\nEverything in ${if (boxes.size == 1) "it" else "them"} is removed for good. There is no bin, and the password does not bring it back.$but", "Delete for good", danger = true) {
            app.io.execute {
                val r = runCatching { v.delete(sel.map { it.path }, withBoxes = true) }
                app.main.post { r.exceptionOrNull()?.let { toast(it.message ?: "Could not delete") }; refresh() }
            }
        }
    }

    private fun rename(e: Entry) {
        Ui.input(this, "Rename", initial = e.name, selectStem = !e.isDir, okText = "Rename") { name ->
            if (name.isEmpty() || name == e.name) return@input
            val v = app.vault ?: return@input
            app.io.execute {
                val r = runCatching { v.rename(e.path, name) }
                app.main.post { r.exceptionOrNull()?.let { toast(it.message ?: "Could not rename") }; refresh() }
            }
        }
    }

    private fun info(e: Entry) {
        val v = app.vault ?: return
        val sb = StringBuilder()
        sb.append("Where: ").append(if (e.parent.isEmpty()) "Vault" else "Vault/${e.parent}").append('\n')
        val box = v.boxes.over(e.path)
        if (box != null) sb.append(if (e.isBox) "Encrypted folder with a password of its own, ${if (box.isOpen) "open" else "locked"}\n" else if (e.box == null) "Not encrypted yet, in \"${box.name}\"\n" else "Encrypted, in \"${box.name}\"\n")
        if (e.isBox && !box!!.isOpen) {
            val (n, size) = v.boxes.stored(box)
            sb.append("Holds: ${if (n == 1) "1 stored file or folder" else "$n stored files and folders"}\nSize: ${Files.size(size)}\n")
        } else if (e.isDir) {
            val all = v.descendants(e.path)
            val files = all.count { !it.isDir }
            sb.append("Holds: $files files, ${all.size - files} folders\n")
            sb.append("Size: ").append(Files.size(all.sumOf { it.size })).append('\n')
            v.boxes.under(e.path).count { !it.isOpen }.let { if (it > 0) sb.append(if (it == 1) "Not counted: a locked encrypted folder in it\n" else "Not counted: $it locked encrypted folders in it\n") }
        } else {
            sb.append("Type: ").append(Files.mime(e.name)).append('\n')
            sb.append("Size: ").append(Files.size(e.size)).append(" (").append(e.size).append(" bytes)\n")
            sb.append("Modified: ").append(Files.date(e.modified)).append('\n')
        }
        Ui.message(this, e.name, sb.toString().trim())
    }

    // ------------------------------------------------------------ settings

    private fun settingsDialog() {
        val v = app.vault ?: return
        val delays = longArrayOf(0, 60_000, 5 * 60_000, 15 * 60_000)
        val delayNames = arrayOf("right away", "after 1 minute", "after 5 minutes", "after 15 minutes")
        val di = delays.indexOf(settings.lockDelayMs).coerceAtLeast(0)
        val free = v.store.freeSpace()
        val rows = arrayOf(
            "Default apps",
            "Show my recovery code",
            "Change PIN",
            "Lock when I leave: ${delayNames[di]}",
            "Check every file",
            "Clear the picture cache",
            "About this vault",
        )
        Ui.dialog(this).setTitle("Settings").setItems(rows) { _, which ->
            when (which) {
                0 -> DefaultApps.settings(this)
                1 -> askPin("Show my recovery code") { s -> showCode(s.code) }
                2 -> askPin("Change PIN") { s -> changePin(s) }
                3 -> Ui.dialog(this).setTitle("Lock when I leave Vault (closing it always locks at once)").setSingleChoiceItems(delayNames, di) { d, w ->
                    settings.lockDelayMs = delays[w]; d.dismiss()
                }.show()
                4 -> checkAll()
                5 -> { Thumbs.wipe(); app.io.execute { Traces.sweep(app) }; toast("Picture cache cleared") }
                6 -> app.io.execute {
                    val speed = runCatching { Vault.scrambleSpeed() }.getOrDefault(0.0)
                    val left = v.olderFormat()
                    val skipped = v.upgradeSkipped()
                    val boxes = v.boxes.list()
                    val boxSpeed = if (boxes.isEmpty()) 0.0 else runCatching { Boxes.speed() }.getOrDefault(0.0)
                    val text = "Folder: ${Stores.describe(settings.treeUri, v.store.label)}\nFiles: ${v.descendants("").count { !it.isDir }}\nSize: ${Files.size(v.totalBytes())}" +
                        (if (free >= 0) "\nFree space: ${Files.size(free)}" else "") +
                        "\nStorage access: " + (if (v.store is com.tjshea.vault.core.FileBlobStore) "direct (fastest)" else "through the file picker") +
                        (if (speed > 0) "\nUnscrambling speed on this device: ${"%.0f".format(speed)} MB a second" else "") +
                        (if (boxes.isNotEmpty()) "\n\nEncrypted folders: ${boxes.size}, ${boxes.count { it.isOpen }} open now, together ${Files.size(boxes.sumOf { v.boxes.stored(it).second })}. What is in locked ones is not counted above." +
                            (if (boxSpeed > 0) " This device opens ${"%.0f".format(boxSpeed)} MB of encrypted files a second." else "") else "") +
                        (if (v.boxes.orphans > 0) "\n\n${v.boxes.orphans} encrypted files belong to a folder whose key is missing, so not even its password opens them. If you have an older copy of the vault folder, the key may be in it." else "") +
                        (if (left.isNotEmpty()) "\n\n${left.size} files saved by an older version are being re-stored in the new, lighter format in the background, one at a time, so they open as fast as new ones. They open normally meanwhile." else "") +
                        (if (skipped > 0) "\n${skipped} of them must wait for more free space (each needs room for a second copy while it is redone)." else "") +
                        (if (Stores.sharedFolder(settings.treeUri)) "\n\nThis vault sits in a folder other apps also use, so Vault never hides what is put there by itself. To add a lot at once, use Add files and folders." else "\n\nTo add a lot at once with File Manager+: move files or whole folders into the folder \"${v.store.label}\". Vault hides them the next time you open it.") +
                        "\n\nEverything is kept with random names in a hidden folder inside that folder; names are sealed, and the start and end of every file are scrambled so nothing can be opened or previewed. In encrypted folders all of every file is encrypted with the folder's password. If this app is removed or breaks, reinstall it, choose \"I have a recovery code\", pick the same folder and type the code. The folder can also be read on a computer with the recovery tool (see the README)."
                    app.main.post { if (!isFinishing && app.vault === v) Ui.message(this, "About this vault", text) }
                }
            }
        }.show()
    }

    private fun askPin(title: String, then: (Settings.Secrets) -> Unit) {
        val wait = settings.lockoutLeftMs()
        if (wait > 0) { toast("Too many wrong tries. Try again in ${(wait + 999) / 1000} s."); return }
        Ui.input(this, title, hint = "Your PIN", pin = true) { pin ->
            app.io.execute {
                val s = settings.openWithPin(pin)
                val msg = if (s == null) {
                    val w = settings.recordFailure()
                    if (w > 0) "Wrong PIN. Wait ${w / 1000} s before the next try." else "Wrong PIN"
                } else { settings.recordSuccess(); null }
                app.main.post { if (s == null) toast(msg!!) else if (app.vault != null) then(s) }
            }
        }
    }

    private fun showCode(code: String) {
        val t = TextView(this).apply {
            text = RecoveryCode.format(code)
            textSize = 26f
            typeface = Typeface.MONOSPACE
            gravity = Gravity.CENTER
            setTextIsSelectable(true)
            setTextColor(getColor(R.color.text))
            setBackgroundResource(R.drawable.code_bg)
            setPadding(dp(12), dp(16), dp(12), dp(16))
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(8), dp(24), 0)
            addView(t)
            addView(TextView(context).apply {
                text = "This code opens your files if the app is removed, breaks, or you forget the PIN. Keep it written down somewhere safe, not on this tablet." +
                    if (app.vault?.boxes?.list()?.isNotEmpty() == true) "\n\nIt does not open encrypted folders: each of them needs its own password besides." else ""
                setTextColor(getColor(R.color.text2))
                setPadding(0, dp(12), 0, 0)
            })
        }
        Ui.dialog(this).setTitle("Recovery code").setView(box).setPositiveButton("Done", null).show()
    }

    private fun changePin(s: Settings.Secrets) {
        Ui.input(this, "New PIN (4 to 8 digits)", pin = true) { a ->
            if (a.length !in 4..8 || !a.all { it.isDigit() }) { toast("Use 4 to 8 digits"); return@input }
            Ui.input(this, "Type the new PIN again", pin = true) { b ->
                if (a != b) { toast("The two PINs did not match"); return@input }
                app.io.execute { settings.setPin(a, s); app.main.post { toast("PIN changed") } }
            }
        }
    }

    private fun checkAll() {
        runJob("Checking every file", "Checked", boxesOf("")) { v, job ->
            val files = v.descendants("").filter { !it.isDir }
            v.boxes.list().count { !it.isOpen }.let { n -> if (n > 0) job.notes.add(if (n == 1) "One encrypted folder is locked and was not checked. Open it first to check it too." else "$n encrypted folders are locked and were not checked. Open them first to check them too.") }
            job.totalItems = files.size
            job.totalBytes = files.sumOf { it.size }
            for (e in files) {
                if (job.cancelled) break
                job.current = e.name
                try {
                    v.reader(e).use { r ->
                        if (r is com.tjshea.vault.core.BoxReader) r.checkEmpty()
                        val buf = ByteArray(128 * 1024)
                        var pos = 0L
                        while (pos < e.size) {
                            if (job.cancelled) break
                            val n = r.read(pos, buf, 0, buf.size)
                            if (n <= 0) throw java.io.IOException("is shorter than it should be")
                            pos += n
                            job.add(n)
                        }
                    }
                } catch (t: Throwable) {
                    job.failed.add("${e.path}: ${t.message}")
                }
                job.doneItems++
            }
        }
    }

    // ------------------------------------------------------------ back

    /** One step back; at the top it closes Vault (from Android 12 on, Back would only put it in the background). */
    private fun goBack() {
        when {
            mode != null -> mode?.finish()
            query != null -> searchItem?.collapseActionView()
            dir.isNotEmpty() -> go(parentOf(dir))
            else -> finish()
        }
    }

    private fun updateBack() {
        if (Build.VERSION.SDK_INT < 33) return
        val want = app.vault != null
        val cb = backCallback as OnBackInvokedCallback?
        if (want && cb == null) {
            val n = OnBackInvokedCallback { goBack() }
            onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, n)
            backCallback = n
        } else if (!want && cb != null) {
            onBackInvokedDispatcher.unregisterOnBackInvokedCallback(cb)
            backCallback = null
        }
    }

    @Deprecated("Below Android 13")
    override fun onBackPressed() {
        if (app.vault != null) goBack() else @Suppress("DEPRECATION") super.onBackPressed()
    }
}
