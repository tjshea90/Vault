package com.tjshea.vault

import android.app.Activity
import android.app.Application
import android.content.BroadcastReceiver
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Process
import com.tjshea.vault.core.Vault
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * Holds the one open vault while it is unlocked, and locks it: when the screen turns off, when Tj leaves
 * the app (after the delay chosen in Settings), and never while Tj is only in a player or picker that
 * Vault itself opened (up to [EXTERNAL_GRACE_MS]).
 */
class VaultApp : Application() {
    companion object {
        lateinit var app: VaultApp
            private set
        const val EXTERNAL_GRACE_MS = 15 * 60 * 1000L
    }

    val main = Handler(Looper.getMainLooper())
    /** Short work: unlocking, listing, small edits. */
    val io: ExecutorService = Executors.newSingleThreadExecutor { r -> Thread({ Process.setThreadPriority(Process.THREAD_PRIORITY_DEFAULT); r.run() }, "vault-io") }
    /** Long work: moving files in and out, copying. One at a time. */
    val jobs: ThreadPoolExecutor = ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS, LinkedBlockingQueue()) { r ->
        Thread({ Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND + 1); r.run() }, "vault-job")
    }
    /** The password step of encrypted folders: slow on purpose, and one at a time (each needs 32 MB for a few seconds). */
    val slow: ExecutorService by lazy { Executors.newSingleThreadExecutor { r -> Thread(r, "vault-password") } }
    /**
     * Upkeep in the background, one small step at a time: moves files 1.0.3 kept in the open folder into
     * the hidden one, and re-stores files of 1.0.3 and 1.0.4 in the light format of 1.1.0, so they open as fast
     * as new ones. It gives way at once to anything Tj is doing (a job, a player, the viewer) and stops when the
     * vault locks.
     */
    private val upkeepThread: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread({ Process.setThreadPriority(Process.THREAD_PRIORITY_LOWEST); r.run() }, "vault-upkeep")
    }
    @Volatile private var viewers = 0
    /** The vault whose storage refused to move a file; not asked again until the next unlock. */
    @Volatile private var noMove: Vault? = null

    lateinit var settings: Settings
        private set

    @Volatile var vault: Vault? = null
        private set

    private val lockListeners = CopyOnWriteArraySet<() -> Unit>()
    private val changeListeners = CopyOnWriteArraySet<() -> Unit>()
    private val changedRunnable = Runnable { for (l in changeListeners) l() }
    private var started = 0
    /** Main screens there are, and whether the last one was closed while another screen of Vault was still going. */
    private var mains = 0
    private var closing = false
    /** True while a screen of Vault is in front of Tj (or about to be). */
    val onScreen: Boolean get() = started > 0
    /** How often Vault had to be locked, counted also while it was not open: [Unlock] sees by it that Tj was away meanwhile. */
    @Volatile var locks = 0
        private set
    /** Set just before Vault opens another app (a player, the picker) on purpose. Main thread. */
    var externalLaunch = false
        set(v) { field = v; main.removeCallbacks(askedOnly) }
    private val lockRunnable: Runnable = object : Runnable {
        override fun run() {
            // A movie or document Vault opened is still being read: wait, then check again.
            if (VaultProvider.openReads() > 0) main.postDelayed(this, 60_000) else lock()
        }
    }
    /**
     * Android's list of apps lies over Vault without stopping it. When Tj closed it without a choice, Vault is in front
     * again and nothing reads from it: leaving it now is leaving it, not going to another app.
     */
    private val askedOnly = Runnable { if (VaultProvider.openReads() == 0) externalLaunch = false }
    private val saveRunnable = Runnable { vault?.let { v -> io.execute { saveCache(v) } } }

    /**
     * Before [onCreate]: when an app saves a file while Vault is not running, Android starts Vault for it and lets [VaultProvider]
     * answer already then.
     */
    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(base)
        app = this
        settings = Settings(this)
    }

    override fun onCreate() {
        super.onCreate()
        // Before the vault can be opened (that waits for this thread): what an app that was killed could not clean up.
        io.execute { Traces.sweep(this); Traces.removeParts(this); Edits.tidy() }
        registerReceiver(object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) { lock() }
        }, IntentFilter(Intent.ACTION_SCREEN_OFF))
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityStarted(a: Activity) {
                started++
                if (a is ViewerActivity) viewers++
                main.removeCallbacks(lockRunnable)
                externalLaunch = false
            }
            override fun onActivityStopped(a: Activity) {
                started--
                if (a is ViewerActivity) viewers--
                if (started == 0 && closing) { closing = false; lock() }
                if (started > 0 || a.isChangingConfigurations) return
                val delay = if (externalLaunch) EXTERNAL_GRACE_MS else settings.lockDelayMs
                if (delay <= 0) lock() else if (vault != null) main.postDelayed(lockRunnable, delay)
            }
            override fun onActivityCreated(a: Activity, b: Bundle?) { if (a is MainActivity) { mains++; closing = false } }
            override fun onActivityResumed(a: Activity) { if (externalLaunch) main.postDelayed(askedOnly, 4_000) }
            override fun onActivityPaused(a: Activity) { main.removeCallbacks(askedOnly) }
            override fun onActivitySaveInstanceState(a: Activity, b: Bundle) {}
            override fun onActivityDestroyed(a: Activity) {
                // Tj closed Vault (Back, or swiped it out of the recent apps): locked at once, whatever the delay and
                // whatever another app still reads. Android may keep the app alive for that other app. The viewer or the
                // picker that was over the main screen can go a moment after it.
                if (a !is MainActivity) return
                mains--
                if (a.isFinishing && mains == 0) { if (started == 0) lock() else closing = true }
            }
        })
    }

    fun isSetUp(): Boolean = settings.treeUri != null && settings.hasPin

    fun unlocked(v: Vault) {
        v.onChange = {
            main.removeCallbacks(saveRunnable)
            main.postDelayed(saveRunnable, 1500)
            VaultProvider.notifyChanged(this)
            main.removeCallbacks(changedRunnable)
            main.postDelayed(changedRunnable, 250)
        }
        v.onStoredAnew = { old, new -> Edits.follow(v, old, new) }
        vault = v
        VaultProvider.notifyRoots(this)
        // Also what was saved in the last moment before this, when [Unlock] had looked already.
        io.execute { saveCache(v); Edits.deliver(v) }
        scheduleUpkeep(v, 5_000)
    }

    /** True while Tj is busy with something that upkeep must not slow down. */
    private fun busy(v: Vault): Boolean =
        vault !== v || jobs.activeCount > 0 || jobs.queue.isNotEmpty() || VaultProvider.openReads() > 0 || viewers > 0

    private fun scheduleUpkeep(v: Vault, delay: Long) {
        main.postDelayed({ if (vault === v) upkeepThread.execute { upkeep(v) } }, delay)
    }

    private fun upkeep(v: Vault) {
        if (busy(v)) return scheduleUpkeep(v, 30_000)
        val stop = { busy(v) }
        runCatching {
            val left = if (noMove === v) emptyList() else v.unmoved()
            if (left.isNotEmpty()) {
                val moved = v.tidy(left, stop)
                if (moved == 0 && !busy(v)) noMove = v // files 1.0.3 left in the folder are moved as they are re-scrambled instead
                else if (vault === v && moved > 0) return scheduleUpkeep(v, 200)
            }
        }
        when (runCatching { v.upgradeOne(stop) }.getOrDefault(Vault.Upkeep.STOPPED)) {
            Vault.Upkeep.DID_ONE -> scheduleUpkeep(v, 200)
            Vault.Upkeep.STOPPED -> scheduleUpkeep(v, 30_000)
            Vault.Upkeep.NOTHING_LEFT -> {}
        }
    }

    /**
     * Reopens the vault through direct storage access when it is allowed now (after Tj allowed it), keeping the
     * same keys and index. Call off the main thread. True when it switched.
     */
    fun useFastestStore(): Boolean {
        val v = vault ?: return false
        if (v.store is com.tjshea.vault.core.FileBlobStore) return false
        if (jobs.activeCount > 0 || jobs.queue.isNotEmpty()) return false
        val tree = settings.treeUri ?: return false
        val store = Stores.open(this, tree)
        if (store !is com.tjshea.vault.core.FileBlobStore) return false
        saveCache(v)
        // No save goes into the one while the other is being opened.
        return synchronized(Edits.STORE) {
            val nv = runCatching { Vault.openWithKeys(store, v.keys, settings.readCache()) }.getOrNull() ?: return false
            val done = java.util.concurrent.CountDownLatch(1)
            main.post {
                if (vault === v) { v.onChange = null; v.boxes.closeAll(); unlocked(nv) }
                done.countDown()
            }
            done.await()
            vault === nv
        }
    }

    /** Long jobs under way (moves, copies): asked to stop when the vault locks, so the next open never races them. */
    val running: MutableSet<Job> = java.util.Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap())

    /** Waits (off the main thread) until the jobs of a vault that was locked have stopped, at most [maxMs]. */
    fun waitForJobs(maxMs: Long) {
        val end = System.currentTimeMillis() + maxMs
        while ((jobs.activeCount > 0 || jobs.queue.isNotEmpty()) && System.currentTimeMillis() < end) Thread.sleep(100)
    }

    /** On the main thread. */
    fun lock() {
        locks++
        val v = vault ?: return
        vault = null
        for (j in running) j.cancelled = true
        // The keys of encrypted folders are overwritten, and their files leave the index.
        v.boxes.closeAll()
        main.removeCallbacks(lockRunnable)
        main.removeCallbacks(saveRunnable)
        // The traces first: what is in memory right here, then (before anything else) what is not.
        Thumbs.wipe()
        ImportActivity.forgetThumbs()
        ViewerActivity.forgetNames()
        Edits.hush()
        val given = VaultProvider.closeOpened()
        io.execute {
            Traces.sweep(this)
            for (u in given) runCatching { revokeUriPermission(u, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            saveCache(v)
        }
        VaultProvider.notifyRoots(this)
        VaultProvider.notifyLocked(this)
        // Right now when this is the main thread, so nothing of the vault is on a screen that is shown again.
        for (l in lockListeners) if (Looper.myLooper() == Looper.getMainLooper()) l() else main.post(l)
    }

    /**
     * Locks one encrypted folder while the vault stays open. Main thread. The names and previews of its files, and the
     * addresses given to other apps for them, end with it; work under way in it stops at its next step.
     */
    fun lockBox(v: Vault, b: com.tjshea.vault.core.Box) {
        for (j in running) if (b in j.touched) j.cancelled = true
        v.boxes.close(b)
        // All previews: also those made of its files before they were encrypted, or that were moved out or deleted since.
        Thumbs.wipe()
        ImportActivity.forgetThumbs()
        val given = VaultProvider.closeOpened(b)
        if (given.isNotEmpty()) io.execute { for (u in given) runCatching { revokeUriPermission(u, Intent.FLAG_GRANT_READ_URI_PERMISSION) } }
    }

    fun addChangeListener(l: () -> Unit) { changeListeners.add(l) }
    fun removeChangeListener(l: () -> Unit) { changeListeners.remove(l) }

    fun addLockListener(l: () -> Unit) { lockListeners.add(l) }
    fun removeLockListener(l: () -> Unit) { lockListeners.remove(l) }

    private fun saveCache(v: Vault) {
        runCatching { settings.writeCache(v.cacheBytes()) }
    }

    fun treeUri(): Uri? = settings.treeUri

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        @Suppress("DEPRECATION")
        if (level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) Thumbs.trim(short = level >= ComponentCallbacks2.TRIM_MEMORY_MODERATE)
    }
}
