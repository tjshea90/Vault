package com.tjshea.vault

import android.os.Binder
import android.os.FileObserver
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.util.Log
import android.widget.Toast
import com.tjshea.vault.core.Entry
import com.tjshea.vault.core.NoSpaceException
import com.tjshea.vault.core.Rand
import com.tjshea.vault.core.SaveBox
import com.tjshea.vault.core.Vault
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Files of the vault that another app changes and saves (1.4.0). Design and reasons: research/EDIT_AND_SAVE_2026-12-30.md. In short:
 *  - to write, the other app gets a real file (so it can jump about in it and cut it, as apps do) in Vault's private cache folder whose name
 *    is removed before anything is in it: nobody can find it, and Android frees it when the last app lets go of it, whatever happens to Vault;
 *  - only when that app closed it properly is it stored in the vault: written, read back and compared, and only then does the
 *    old version go. An app that crashed in the middle leaves the file as it was, with what it had written next to it. An
 *    empty file is never stored;
 *  - a save that comes while Vault is locked is kept encrypted (SaveBox) and goes in at the next unlock.
 * Everything here happens on one thread of its own, but for the short work of handing a file over.
 */
object Edits {
    /** An app that changes a file in place gets a copy of it to work in; a bigger file than this it can only read, or save as a whole. */
    const val LIMIT = 128L shl 20
    /** An app that keeps a file open and changes it in place (PDF apps do for hours) is done with a change when it wrote nothing for so long. */
    private const val IDLE_MS = 5_000L
    /** From the end of an app until the last of its files is told to be closed. */
    private const val DEAD_MS = 500L
    private const val RETRY_MS = 30_000L
    private const val TRIES = 40
    private const val WAIT_MS = 20_000L
    private const val MARGIN = 16L shl 20

    private val app get() = VaultApp.app
    val saves by lazy { SaveBox(File(VaultApp.app.noBackupFilesDir, "edits")) }

    /**
     * Held while a save goes into a vault, and while a vault is opened and what waited is put in: so two Vault objects never work on
     * one file, and whoever sees the vault sees what was saved. Never waited for on the main thread.
     */
    val STORE = Any()

    private val h: Handler by lazy { Handler(HandlerThread("vault-edits").apply { start() }.looper) }
    private val works: MutableSet<Work> = ConcurrentHashMap.newKeySet()

    private enum class End { CLEAN, FAILED, CUT, TAKEN }
    private class Stamp(val size: Long, val sec: Long, val nano: Long) {
        fun same(o: Stamp) = size == o.size && sec == o.sec && nano == o.nano
    }
    /** The other app went on writing while its file was being read. */
    private class StillWritten : IOException("it is still being written")

    // ------------------------------------------------------------ files handed out

    /** [e] is about to be opened by an app that may change it, under the address [code]: noted, so that it can save also when Vault is locked by then. */
    fun expect(v: Vault, code: String, e: Entry) = soon { note(v, code, entry(v, code) ?: e) }

    /** On the edits' thread, after [ms]. Nothing that goes wrong there may end the app. */
    private fun soon(ms: Long = 0, what: () -> Unit) { h.postDelayed({ guard(what) }, ms) }
    private fun guard(what: () -> Unit) { try { what() } catch (x: Exception) { Log.e("Vault", "an edited file", x) } }

    private fun note(v: Vault, code: String, e: Entry): Boolean =
        runCatching { saves.note(v, code, e) }.onFailure { Log.w("Vault", "could not note an opened file", it) }.isSuccess

    /** The file that the address [code] stands for now, wherever it was moved and however often it was saved since; null when it can't be known. */
    fun entry(v: Vault, code: String): Entry? = saves.origin(v, code)?.let { v.find(it) }

    /**
     * The file [e] of the open vault [v] with the address [code], for an app that wants to write (every mode but "r"). Both are
     * null while Vault, or the encrypted folder, is locked: then only a whole new version is taken. After [settle].
     */
    fun open(code: String, mode: String, v: Vault?, e: Entry?): ParcelFileDescriptor {
        val flags = ParcelFileDescriptor.parseMode(mode)
        val whole = mode == "w" || 't' in mode
        for (w in works) if (w.told == w.handed && !w.alive()) soon { end(w) }
        if (!whole) {
            if (v == null || e == null) throw FileNotFoundException("Vault is locked")
            if (e.size > LIMIT) throw FileNotFoundException("Too big to be changed in place")
            shared(code, e)?.hand(flags)?.let { return it }
        }
        // Only when there is no note that leads to it: a save of another app may be changing that one right now.
        if (v != null && e != null && entry(v, code) == null) note(v, code, e)
        if (!saves.has(code)) throw FileNotFoundException("Could not get ready for a save")
        val old = e?.size ?: 0
        // Refused now, while the app still has everything, rather than after it thinks that it has saved.
        val free = v?.store?.freeSpace() ?: -1
        if (app.cacheDir.usableSpace < 2 * old + MARGIN || (free >= 0 && free < old + MARGIN)) throw FileNotFoundException("Not enough free space")
        val w = Work(code, whole, saves.encrypted(code), e?.blob)
        try {
            val pfd = w.hand(flags) ?: throw IOException("closed")
            try {
                if (!whole) w.fill(pfd, v!!, e!!)
                works.add(w)
                return pfd
            } catch (t: Throwable) {
                pfd.close()
                throw t
            }
        } catch (t: Throwable) {
            w.drop()
            Log.w("Vault", "could not open a file for writing", t)
            throw FileNotFoundException("Could not open the file for writing")
        }
    }

    /** What an app that is changing [e] in place has now: whoever reads the file meanwhile sees that, as in any folder. */
    fun reading(code: String, e: Entry): ParcelFileDescriptor? = shared(code, e)?.reader()

    private fun shared(code: String, e: Entry): Work? = works.firstOrNull { it.code == code && !it.whole && !it.spoiled && it.blob == e.blob }

    /** True while any app has a file open to change it, or what it saved is being stored. */
    fun busy(): Boolean = works.isNotEmpty()

    /** Waits until what an app has saved at the address [code] before now is stored, so that what is read next is the new version. */
    fun settle(code: String) {
        if (works.none { it.code == code } || Looper.myLooper() == h.looper || Looper.myLooper() == Looper.getMainLooper()) return
        val done = CountDownLatch(1)
        // Android tells of a closed file on the same thread, and always before a message that was sent later.
        h.post { done.countDown() }
        done.await(WAIT_MS, TimeUnit.MILLISECONDS)
    }

    /** One file another app writes to. Everything but [hand], [reader] and what they need is for the edits' thread. */
    private class Work(val code: String, val whole: Boolean, val secret: Boolean, @Volatile var blob: String?) {
        private val own: ParcelFileDescriptor
        private val self: File
        /** Kept here: Android stops telling when nobody holds it. */
        private val watch: FileObserver
        /** The apps that have it. */
        private val pids: MutableSet<Int> = ConcurrentHashMap.newKeySet()
        /** How often it was handed over, how many of those were told to be closed, and how many were really let go. */
        @Volatile var handed = 0; private set
        @Volatile var told = 0
        /** Everybody is done with it: not handed over any more. */
        private var sealed = false
        var shut = 0
        var end = End.CLEAN
        /** Decided once, when it ended: it was cut off in the middle. */
        var cut: Boolean? = null
        /** Its app said that it failed in the middle: nothing of it is wanted any more. */
        @Volatile var spoiled = false
        @Volatile var over = false; private set
        /** How it was when it was last stored (or handed over). */
        @Volatile var stored = Stamp(0, 0, 0)
        @Volatile var touched = 0L
        @Volatile var ticking = false
        var notBefore = 0L
        var tries = 0
        var retrying = false
        /** The time of the save of it that waits, or waited, for the vault to be opened. */
        @Volatile var putAt = 0L
        var said = false

        init {
            val f = File(app.cacheDir.apply { mkdirs() }, "edit-" + Rand.hex(8))
            try {
                own = ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY or ParcelFileDescriptor.MODE_CREATE)
            } finally {
                f.delete()
            }
            // From here on it has no name, and is only reached through what holds it open.
            self = File("/proc/self/fd/${own.fd}")
            @Suppress("DEPRECATION")
            watch = object : FileObserver(self.path, if (whole) CLOSE_WRITE else CLOSE_WRITE or MODIFY) {
                override fun onEvent(event: Int, path: String?) {
                    if (event and CLOSE_WRITE != 0) soon { shut(this@Work) }
                    if (event and MODIFY != 0) { touched = SystemClock.uptimeMillis(); if (!ticking) { ticking = true; soon(IDLE_MS) { tick(this@Work) } } }
                }
            }
            watch.startWatching()
        }

        /** The file for the other app; null when this one is done with. */
        @Synchronized fun hand(flags: Int): ParcelFileDescriptor? {
            if (sealed || over) return null
            val p = ParcelFileDescriptor.open(self, flags and ParcelFileDescriptor.MODE_CREATE.inv() or if (whole) ParcelFileDescriptor.MODE_TRUNCATE else 0, h) { x -> guard { closed(this, x) } }
            pids.add(Binder.getCallingPid())
            handed++
            return p
        }

        /** True when everybody it was handed to is done with it; from then on nobody gets it any more. */
        @Synchronized fun seal(): Boolean { if (told == handed) sealed = true; return sealed }

        @Synchronized fun reader(): ParcelFileDescriptor? = if (sealed || over) null else ParcelFileDescriptor.open(self, ParcelFileDescriptor.MODE_READ_ONLY)

        /** Writes the present content through [pfd] without moving the place the other app starts at. */
        fun fill(pfd: ParcelFileDescriptor, v: Vault, e: Entry) = v.reader(e).use { r ->
            val buf = ByteArray(256 * 1024)
            var pos = 0L
            while (pos < e.size) {
                val n = r.read(pos, buf, 0, buf.size)
                if (n <= 0) throw IOException("The file is shorter than it should be")
                var o = 0
                while (o < n) o += Os.pwrite(pfd.fileDescriptor, buf, o, n - o, pos + o)
                pos += n
            }
            if (secret) buf.fill(0)
            // Files are stamped with a clock that is a few milliseconds coarse: an old date makes the very first change show for sure.
            if (!self.setLastModified(1_000_000_000_000L)) Thread.sleep(20)
            stored = stamp()
            if (stored.size != e.size) throw IOException("The working copy is not whole")
        }

        fun stamp(): Stamp = Os.fstat(own.fileDescriptor).let { Stamp(it.st_size, it.st_mtim.tv_sec, it.st_mtim.tv_nsec) }

        /** Whether an app that has it is still running. */
        fun alive(): Boolean = pids.any { try { Os.kill(it, 0); true } catch (x: ErrnoException) { x.errno != OsConstants.ESRCH } }

        /** All that is in it, as it was at [s]; an error at the end when something was written meanwhile. */
        fun input(s: Stamp): InputStream = object : InputStream() {
            private var pos = 0L
            override fun read(): Int { val b = ByteArray(1); return if (read(b, 0, 1) < 0) -1 else b[0].toInt() and 0xff }
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (len == 0) return 0
                val n = if (pos >= s.size) 0 else Os.pread(own.fileDescriptor, b, off, minOf(len.toLong(), s.size - pos).toInt(), pos)
                if (n <= 0) { if (pos != s.size || !stamp().same(s)) throw StillWritten(); return -1 }
                pos += n
                return n
            }
        }

        /** Done with. What was of an encrypted folder is written over first. */
        @Synchronized fun drop() {
            if (over) return
            over = true
            works.remove(this)
            watch.stopWatching()
            if (secret) runCatching {
                ParcelFileDescriptor.open(self, ParcelFileDescriptor.MODE_READ_WRITE).use { p ->
                    val zero = ByteArray(256 * 1024)
                    var left = p.statSize
                    var pos = 0L
                    while (left > 0) { val n = Os.pwrite(p.fileDescriptor, zero, 0, minOf(left, zero.size.toLong()).toInt(), pos); pos += n; left -= n }
                    Os.fdatasync(p.fileDescriptor)
                }
            }
            runCatching { own.close() }
        }
    }

    // ------------------------------------------------------------ what becomes of them (on the edits' thread)

    /** Android says how the other app closed one of its files; [x] is null when it did so properly. */
    private fun closed(w: Work, x: IOException?) {
        w.told++
        when {
            x == null -> {
                if (w.end != End.TAKEN) w.end = End.CLEAN
                if (w.told == w.handed) keep(w, false)
            }
            x is ParcelFileDescriptor.FileDescriptorDetachedException -> w.end = End.TAKEN // given to other code of that app: over when that lets it go
            x.message.orEmpty().startsWith("Remote error") -> { w.end = End.FAILED; w.spoiled = true }
            else -> { // it crashed, was ended, or forgot to close it
                w.end = End.CUT
                soon(DEAD_MS) { end(w) }
            }
        }
    }

    /** One of its writers really let go of it. */
    private fun shut(w: Work) {
        w.shut++
        if (w.told == w.handed && w.shut >= w.handed) end(w)
        else soon(DEAD_MS) { if (w.shut >= w.handed || !w.alive()) end(w) }
    }

    /** Nobody can write to it any more. */
    private fun end(w: Work) {
        if (w.over || !w.seal()) return
        // Its app is gone: whether what it had written is all of it, nobody can say.
        val cut = w.cut ?: (w.end == End.CUT || (w.end == End.TAKEN && !w.alive())).also { w.cut = it }
        if (keep(w, cut)) w.drop()
    }

    /** An app that changes a file in place wrote nothing for a while: stored too, although it still has it open. */
    private fun tick(w: Work) {
        w.ticking = false
        if (w.over || w.spoiled) return
        val s = w.stamp()
        // Cut shorter than it was: it may be in the middle of writing it anew, so only a proper end counts.
        if (s.same(w.stored) || s.size < w.stored.size || synchronized(STORE) { overtaken(w) }) return
        val now = SystemClock.uptimeMillis()
        val wait = maxOf(w.touched + IDLE_MS, w.notBefore) - now
        if (wait > 0) { w.ticking = true; soon(wait) { tick(w) }; return }
        keep(w, false)
        // A big file is not stored again and again.
        w.notBefore = SystemClock.uptimeMillis().let { it + 20 * (it - now) }
    }

    /** Stores [w] when something in it is new; false when it has to be tried again. */
    private fun keep(w: Work, unfinished: Boolean): Boolean {
        if (w.over || w.spoiled) return true
        if (w.retrying) return false
        val s = w.stamp()
        if (s.size == 0L || s.same(w.stored)) return true
        try {
            store(w, s, unfinished)
            w.stored = s
            w.tries = 0
            return true
        } catch (x: StillWritten) {
            if (!w.ticking) { w.ticking = true; w.touched = SystemClock.uptimeMillis(); soon(IDLE_MS) { tick(w) } }
            return false
        } catch (x: Throwable) {
            Log.w("Vault", "could not store a save (try ${w.tries + 1})", x)
            if (w.tries++ == 0) tell(if (x is NoSpaceException || noRoom(x)) "There is no room for what you saved. Free some space: Vault keeps trying for a while." else "What you saved could not be stored yet. Vault keeps trying for a while.")
            if (w.tries >= TRIES) { tell("What you saved could not be stored. The file is as it was."); return true }
            w.retrying = true
            soon(RETRY_MS) { w.retrying = false; if (w.told == w.handed) end(w) else keep(w, unfinished) }
            return false
        }
    }

    private fun noRoom(x: Throwable): Boolean = generateSequence(x) { it.cause }.take(5).any { it is ErrnoException && it.errno == OsConstants.ENOSPC || it.message.orEmpty().contains("ENOSPC") }

    /**
     * True when the file was saved by someone else since [w], which is changed in place, was made from it: stored in its place, [w]
     * would undo that save.
     */
    private fun overtaken(w: Work): Boolean {
        if (w.whole) return false
        val o = app.vault?.let { v -> saves.origin(v, w.code)?.let { v.find(it) } ?: return false }
        return if (o != null) o.blob != w.blob else saves.waiting(w.code).let { it != null && it.time != w.putAt }
    }

    private fun store(w: Work, s: Stamp, unfinished: Boolean) = synchronized(STORE) {
        val v = app.vault
        val now = System.currentTimeMillis()
        val o = v?.let { saves.origin(it, w.code) }
        val other = !unfinished && overtaken(w)
        if (o != null) try {
            if (unfinished || other) {
                val e = v.saveBeside(o, w.input(s), s.size, now)
                tell(if (other) "The file was saved by another app meanwhile. What this one saved is next to it as \"${e.name}\"."
                    else "The other app stopped in the middle of saving. The file is as it was; what had been written is next to it as \"${e.name}\".")
            } else {
                val e = v.save(o, w.input(s), s.size, now)
                // In this order: cut off in between, an older save that still waited could otherwise take the place of this one.
                saves.superseded(w.code)
                note(v, w.code, e)
                w.blob = e.blob
                w.said = false
            }
            return@synchronized
        } catch (x: StillWritten) {
            throw x
        } catch (x: Throwable) {
            Log.w("Vault", "a save can't go into the vault now, so it is kept until the next time", x)
        }
        saves.put(w.code, w.input(s), s.size, now, unfinished || other)
        if (!unfinished && !other) w.putAt = now
        if (!w.said) tell(if (v == null) "Vault is locked. What you saved is kept and goes in when you open Vault." else if (o == null) "The encrypted folder is locked. What you saved is kept and goes in when you open the folder."
            else "What you saved can't go into the vault right now. It is kept and goes in the next time you open Vault.")
        w.said = true
    }

    // ------------------------------------------------------------ what was saved while Vault was locked

    /** Puts in what waited for the vault [v], or for an encrypted folder that is open now. Not on the main thread; before Tj sees what is there. */
    fun deliver(v: Vault) {
        if (saves.nothingWaits()) return
        // Whatever is wrong here, the vault opens.
        runCatching { synchronized(STORE) {
            var why: Throwable? = null
            val got = saves.deliver(v) { l, x -> why = x; Log.w("Vault", "a save that waited can't go in: ${l.code}", x) }
            // An app may still have the file open that it saved while Vault was locked: what it saves next takes the place of that.
            for (d in got) if (!d.unfinished) d.stored?.let { e -> for (w in works) if (w.code == d.code && w.putAt == e.modified) w.blob = e.blob }
            val bad = got.filter { it.damaged }
            val good = got.filter { !it.damaged }
            if (good.size == 1) tell("\"${good[0].name}\", saved while it was locked, is in Vault now.") else if (good.size > 1) tell("${good.size} files saved while they were locked are in Vault now.")
            if (bad.isNotEmpty()) tell("What was saved to \"${bad[0].name}\" while it was locked is damaged and could not be stored. The file is as it was.")
            why?.let { tell(if (it is NoSpaceException) "There is no room for what was saved while Vault was locked. Free some space, then open Vault again." else "Something saved while Vault was locked could not be stored yet. It is kept, and tried again the next time you open Vault.") }
        } }.onFailure { Log.w("Vault", "what waited could not be looked through", it) }
    }

    /** At the start of the app: notes and half-written files nobody needs any more. */
    fun tidy() { synchronized(STORE) { runCatching { saves.tidy() } } }

    private fun tell(what: String) { app.main.post { Toast.makeText(app, what, Toast.LENGTH_LONG).show() } }
}
