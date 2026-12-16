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
    val jobs: ExecutorService = Executors.newSingleThreadExecutor { r -> Thread({ Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND + 1); r.run() }, "vault-job") }

    lateinit var settings: Settings
        private set

    @Volatile var vault: Vault? = null
        private set

    private val lockListeners = CopyOnWriteArraySet<() -> Unit>()
    private val changeListeners = CopyOnWriteArraySet<() -> Unit>()
    private val changedRunnable = Runnable { for (l in changeListeners) l() }
    private var started = 0
    /** Set just before Vault opens another app (a player, the picker) on purpose. */
    @Volatile var externalLaunch = false
    private val lockRunnable: Runnable = object : Runnable {
        override fun run() {
            // A movie or document Vault opened is still being read: wait, then check again.
            if (VaultProvider.openReads.get() > 0) main.postDelayed(this, 60_000) else lock()
        }
    }
    private val saveRunnable = Runnable { vault?.let { v -> io.execute { saveCache(v) } } }

    override fun onCreate() {
        super.onCreate()
        app = this
        settings = Settings(this)
        registerReceiver(object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) { lock() }
        }, IntentFilter(Intent.ACTION_SCREEN_OFF))
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityStarted(a: Activity) {
                started++
                main.removeCallbacks(lockRunnable)
                externalLaunch = false
            }
            override fun onActivityStopped(a: Activity) {
                started--
                if (started > 0 || vault == null || a.isChangingConfigurations) return
                val delay = if (externalLaunch) EXTERNAL_GRACE_MS else settings.lockDelayMs
                if (delay <= 0) lock() else main.postDelayed(lockRunnable, delay)
            }
            override fun onActivityCreated(a: Activity, b: Bundle?) {}
            override fun onActivityResumed(a: Activity) {}
            override fun onActivityPaused(a: Activity) {}
            override fun onActivitySaveInstanceState(a: Activity, b: Bundle) {}
            override fun onActivityDestroyed(a: Activity) {}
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
        vault = v
        VaultProvider.notifyRoots(this)
        io.execute { saveCache(v); Thumbs.prune(v) }
    }

    fun lock() {
        val v = vault ?: return
        vault = null
        main.removeCallbacks(lockRunnable)
        main.removeCallbacks(saveRunnable)
        io.execute { saveCache(v) }
        VaultProvider.notifyRoots(this)
        for (l in lockListeners) main.post(l)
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
        if (level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) Thumbs.trim()
    }
}
