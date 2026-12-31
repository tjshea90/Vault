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
 *  - a save that comes while Vault is locked is kept encrypted (SaveBox) and goes in at the next unlock;
 *  - of several saves of one file the last one counts, also when an earlier one could only be stored later. What was made from an older
 *    version than the one that is there now goes next to the file.
 * Everything here happens on one thread of its own, but for the short work of handing a file over.
 */
object Edits {
    /** An app that changes a file in place gets a copy of it to work in; a bigger file than this it can only read, or save as a whole. */
    const val LIMIT = 128L shl 20
    /** An app that keeps a file open and changes it in place (PDF apps do for hours) is done with a change when it wrote nothing for so long. */
    private const val IDLE_MS = 5_000L
    /** The same, after it closed the file properly and has it open a second time. */
    private const val QUICK_MS = 300L
    /** From the end of an app until the last of its files is told to be closed. */
    private const val DEAD_MS = 500L
    private const val RETRY_MS = 30_000L
    private const val TRIES = 40
    private const val WAIT_MS = 20_000L
    private const val MARGIN = 16L shl 20
    /** With less free space than this while an app writes, its last words may have been refused: it closes its file like any other then. */
    private const val FULL = 4L shl 20

    private val app get() = VaultApp.app
    val saves by lazy { SaveBox(File(VaultApp.app.noBackupFilesDir, "edits")) }

    /**
     * Held while a save goes into a vault, and while a vault is opened and what waited is put in: so two Vault objects never work on
     * one file, and whoever sees the vault sees what was saved. Never waited for on the main thread.
     */
    val STORE = Any()

    private val h: Handler by lazy { Handler(HandlerThread("vault-edits").apply { start() }.looper) }
    private val works: MutableSet<Work> = ConcurrentHashMap.newKeySet()

    /** The last whole version of a file that was stored or kept: its place among all saves, and which app it was from. */
    private class Last(val turn: Long, val uid: Int, val whole: Boolean)
    /** By address. The edits' thread only. */
    private val newest = HashMap<String, Last>()
    private var turns = 0L

    private enum class End { CLEAN, FAILED, CUT, TAKEN }
    private class Stamp(val size: Long, val sec: Long, val nano: Long) {
        fun same(o: Stamp) = size == o.size && sec == o.sec && nano == o.nano
    }
    /** The other app went on writing while its file was being read. */
    private class StillWritten : IOException("it is still being written")

    // ------------------------------------------------------------ files handed out

    /** [e] is about to be opened by an app that may change it, under the address [code]: noted, so that it can save also when Vault is locked by then. */
    fun expect(v: Vault, code: String, e: Entry) = soon { synchronized(v.opLock) { note(v, code, entry(v, code) ?: e) } }

    /** On the edits' thread, after [ms]. Nothing that goes wrong there may end the app. */
    private fun soon(ms: Long = 0, what: () -> Unit) { h.postDelayed({ guard(what) }, ms) }
    private fun guard(what: () -> Unit) { try { what() } catch (x: Exception) { log("an edited file", x) } }

    /** Never the words of an error: they can hold the name of a file. */
    private fun log(what: String, x: Throwable) {
        val at = x.stackTrace.firstOrNull { it.className.startsWith("com.tjshea.") }
        Log.w("Vault", "$what: ${generateSequence(x) { it.cause }.take(4).joinToString(" < ") { it.javaClass.simpleName }}${if (at != null) " at ${at.fileName}:${at.lineNumber}" else ""}")
    }

    private fun note(v: Vault, code: String, e: Entry): Boolean =
        runCatching { saves.note(v, code, e) }.onFailure { log("could not note an opened file", it) }.isSuccess

    /**
     * Vault itself stored the file [old] anew as [new], both are there ([Vault.onStoredAnew]): its address and what is being changed under that
     * go with it. If the address can't, it ends: a save must never bring the file back where it was, out of its encrypted folder.
     */
    fun follow(v: Vault, old: Entry, new: Entry) {
        val code = runCatching { saves.codeFor(v, old) }.getOrNull() ?: return
        // An older version that was left beside the file has no say in where the address leads.
        val leads = saves.origin(v, code)?.let { o -> listOf(o.next, o.blob).firstOrNull { it.isNotEmpty() && (it == old.blob || v.find(Vault.Origin(it, "", -1, -1)) != null) } }
        if (leads != null && leads != old.blob) return
        if (saves.has(code) && !note(v, code, new) && !saves.waits(code)) saves.forget(code)
        for (w in works) if (w.code == code && w.blob == old.blob) { w.blob = new.blob; if (new.box != null) w.secret = true }
    }

    /** The file that the address [code] stands for now, wherever it was moved and however often it was saved since; null when it can't be known. */
    fun entry(v: Vault, code: String): Entry? = saves.origin(v, code)?.let { v.find(it) }

    /**
     * The file [e] of the open vault [v] with the address [code], for an app that wants to write (every mode but "r"). Both are
     * null while Vault, or the encrypted folder, is locked: then only a whole new version is taken. After [settle].
     */
    fun open(code: String, mode: String, v: Vault?, e: Entry?): ParcelFileDescriptor {
        val flags = ParcelFileDescriptor.parseMode(mode)
        val whole = mode == "w" || 't' in mode
        if (app.vault?.let { saves.gone(it, code) } == true) throw FileNotFoundException("The encrypted folder of this file is gone")
        for (w in works) if (w.told == w.handed && !w.alive()) soon { end(w) }
        if (!whole) {
            if (v == null || e == null) throw FileNotFoundException("Vault is locked")
            if (e.size > LIMIT) throw FileNotFoundException("Too big to be changed in place")
            shared(code, e)?.hand(flags)?.let { return it }
        }
        // Only when there is no note that leads to it: a save of another app may be changing that one right now.
        if (v != null && e != null) synchronized(v.opLock) { if (entry(v, code) == null) note(v, code, e) }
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
            log("could not open a file for writing", t)
            throw FileNotFoundException("Could not open the file for writing")
        }
    }

    /** What an app that is changing [e] in place has now: whoever reads the file meanwhile sees that, as in any folder. */
    fun reading(code: String, e: Entry): ParcelFileDescriptor? = shared(code, e)?.reader()

    private fun shared(code: String, e: Entry): Work? = works.firstOrNull { it.code == code && !it.whole && !it.spoiled && !it.starved && it.cut != true && it.blob == e.blob }

    /** True while any app has a file open to change it, or what it saved is being stored. */
    fun busy(): Boolean = works.isNotEmpty()

    /** Waits until what an app has saved at the address [code] before now is stored (once more, if that didn't work yet), so that what is read next is the new version. */
    fun settle(code: String) {
        if (works.none { it.code == code } || Looper.myLooper() == h.looper || Looper.myLooper() == Looper.getMainLooper()) return
        val done = CountDownLatch(1)
        // Android tells of a closed file on the same thread, before the messages that are due. Twice, as it could look just before this one came.
        h.post { h.post { for (w in works) if (w.code == code) guard { retry(w) }; done.countDown() } }
        done.await(WAIT_MS, TimeUnit.MILLISECONDS)
        // One that went to other code of its app is stored a moment after that let it go.
        val end = SystemClock.uptimeMillis() + 4 * DEAD_MS
        while (works.any { it.code == code && it.leaving } && SystemClock.uptimeMillis() < end) Thread.sleep(20)
    }

    /**
     * Vault is open and the file with the address [code] is about to be read, or changed in place: a save of it that waits all the same (there
     * was no room for it) goes in first. If it still can't, it is remembered that the app gets the older content ([content]).
     */
    fun before(code: String, content: Boolean) {
        val v = app.vault ?: return
        if (saves.waiting(code) == null || Looper.myLooper() == h.looper || Looper.myLooper() == Looper.getMainLooper()) return
        deliver(v, code, now = content)
        if (content) synchronized(STORE) { if (saves.origin(v, code) != null) saves.olderGiven(code) }
    }

    /** One file another app writes to. Everything but [hand], [reader] and what they need is for the edits' thread. */
    private class Work(val code: String, val whole: Boolean, @Volatile var secret: Boolean, @Volatile var blob: String?) {
        private val own: ParcelFileDescriptor
        private val self: File
        /** Kept here: Android stops telling when nobody holds it. */
        private val watch: FileObserver
        /** The apps that have it. */
        private val pids: MutableSet<Int> = ConcurrentHashMap.newKeySet()
        val uid = Binder.getCallingUid()
        /** How often it was handed over, how many of those were told to be closed, and how many were really let go. */
        @Volatile var handed = 0; private set
        @Volatile var told = 0
        /** Everybody is done with it: not handed over any more. */
        private var sealed = false
        @Volatile var shut = 0
        @Volatile var end = End.CLEAN
        /** Other code of its app let it go, which counts a moment later. */
        val leaving: Boolean get() = !over && end == End.TAKEN && shut >= handed
        /** Decided once, when it ended: it was cut off in the middle. */
        @Volatile var cut: Boolean? = null
        /** Its app said that it failed in the middle: nothing of it is wanted any more. */
        @Volatile var spoiled = false
        @Volatile var over = false; private set
        /** How it was when it was last stored (or handed over). */
        @Volatile var stored = Stamp(0, 0, 0)
        /** Its present content is in it, and what is written from here on is the other app's. */
        @Volatile private var filled = whole
        @Volatile var touched = 0L
        @Volatile var ticking = false
        var notBefore = 0L
        var tries = 0
        /** When it could not be stored for the first time. */
        var since = 0L
        /** It could not be stored, and waits for the next try: the number of that. */
        var retrying = 0L
        /** The time of the save of it that waits, or waited, for the vault to be opened. */
        @Volatile var putAt = 0L
        /** The disk was full while it was being written. */
        @Volatile var starved = false
        /** Since it was last stored it was shorter than then: written anew in place, so nobody can tell from outside when it is whole. */
        @Volatile var anew = false
        /** How it was when one of several closed it properly. */
        var proper: Stamp? = null
        /** Somebody else saved the file since this one, which is changed in place, was made from it. */
        @Volatile var passed = false
        /** Its place among all saves, given when it (as it is at [turnFor]) is first tried; tried again, it keeps it. */
        var turn = 0L
        var turnFor: Stamp? = null
        /** There while something in it is not stored yet ([SaveBox.begin]). */
        private var mark: File? = null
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
            watch = object : FileObserver(self.path, CLOSE_WRITE or MODIFY) {
                override fun onEvent(event: Int, path: String?) {
                    if (event and CLOSE_WRITE != 0) soon { shut(this@Work) }
                    if (event and MODIFY != 0) written()
                }
            }
            watch.startWatching()
            if (whole) begun()
        }

        /** The other app wrote something. On the thread of Android's file watcher. */
        private fun written() {
            if (!filled) return
            if (!starved && full()) starved = true
            if (whole) return
            // It can be done with by now, and closed. Or this is a late word of [fill].
            val s = runCatching { stamp() }.getOrNull() ?: return
            if (s.same(stored)) return
            begun()
            if (s.size < stored.size) anew = true
            touched = SystemClock.uptimeMillis()
            if (!ticking) { ticking = true; soon(IDLE_MS) { tick(this) } }
        }

        @Synchronized private fun begun() { if (mark == null && !over) mark = runCatching { saves.begin(code) }.getOrNull() }
        /** All that is in it is stored, or not wanted. */
        @Synchronized fun ended() { mark?.delete(); mark = null }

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

        /** To read what is in it; not one that will be written over at its end. */
        @Synchronized fun reader(): ParcelFileDescriptor? = if (sealed || over || secret) null else ParcelFileDescriptor.open(self, ParcelFileDescriptor.MODE_READ_ONLY)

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
            filled = true
        }

        fun stamp(): Stamp = Os.fstat(own.fileDescriptor).let { Stamp(it.st_size, it.st_mtim.tv_sec, it.st_mtim.tv_nsec) }

        /** Whether only one app ever had it. */
        fun alone(): Boolean = pids.size == 1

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
            ended()
        }
    }

    private fun full() = app.cacheDir.usableSpace < FULL

    // ------------------------------------------------------------ what becomes of them (on the edits' thread)

    /** Android says how the other app closed one of its files; [x] is null when it did so properly. */
    private fun closed(w: Work, x: IOException?) {
        w.told++
        when {
            x == null -> {
                if (w.end != End.TAKEN) w.end = End.CLEAN
                if (full()) w.starved = true
                if (w.told == w.handed) keep(w, w.starved || w.cut == true)
                // Only when nobody else can be in the middle of writing it.
                else if (w.alone()) { w.proper = w.stamp(); soon(QUICK_MS) { tick(w) } }
            }
            x is ParcelFileDescriptor.FileDescriptorDetachedException -> w.end = End.TAKEN // given to other code of that app: over when that lets it go
            // Of several one says that it failed: what the others write may be built on that.
            x.message.orEmpty().startsWith("Remote error") -> { w.end = End.FAILED; if (w.handed > 1) w.cut = true else w.spoiled = true }
            else -> { // it crashed, was ended, or forgot to close it
                w.end = End.CUT
                soon(DEAD_MS) { end(w) }
            }
        }
    }

    /** One of its writers really let go of it. */
    private fun shut(w: Work) {
        w.shut++
        // An app that was ended is still there for a moment when its files are closed.
        if (w.told == w.handed && w.shut >= w.handed && w.end != End.TAKEN) return end(w)
        // That was all of it: its place among the saves is from now, not from when it is stored.
        if (w.told == w.handed && w.shut >= w.handed && !w.over) place(w, w.stamp())
        soon(DEAD_MS) { if (w.shut >= w.handed || !w.alive()) end(w) }
    }

    /** Nobody can write to it any more. */
    private fun end(w: Work) {
        if (w.over || !w.seal()) return
        // Its app is gone, or could not write any more: whether what is there is all of it, nobody can say.
        val cut = w.cut ?: (w.starved || w.end == End.CUT || (w.end == End.TAKEN && !w.alive())).also { w.cut = it }
        if (keep(w, cut)) w.drop()
    }

    /** An app that changes a file in place wrote nothing for a while: stored too, although it still has it open. */
    private fun tick(w: Work) {
        w.ticking = false
        if (w.over || w.spoiled || w.starved || w.cut == true) return
        val s = w.stamp()
        val proper = w.proper?.same(s) == true
        if (s.same(w.stored)) return w.ended()
        // Being written anew, or cut shorter: only a proper end says that it is all there. What was overtaken waits for its end too.
        if (!proper && (w.anew || s.size < w.stored.size) || synchronized(STORE) { overtaken(w) }) return
        val now = SystemClock.uptimeMillis()
        val wait = if (proper) w.touched + QUICK_MS - now else maxOf(w.touched + IDLE_MS, w.notBefore) - now
        if (wait > 0) { w.ticking = true; soon(wait) { tick(w) }; return }
        keep(w, false)
        // A big file is not stored again and again.
        w.notBefore = SystemClock.uptimeMillis().let { it + 20 * (it - now) }
    }

    /** Stores [w] when something in it is new; false when it has to be tried again. */
    private fun keep(w: Work, unfinished: Boolean): Boolean {
        if (w.over || w.spoiled) return true
        if (w.retrying != 0L) return false
        val s = w.stamp()
        if (s.size == 0L || s.same(w.stored)) return true
        place(w, s)
        try {
            store(w, s, unfinished)
            w.stored = s
            w.anew = false
            w.tries = 0
            if (w.end != End.TAKEN) w.ended()
            return true
        } catch (x: StillWritten) {
            if (!w.ticking) { w.ticking = true; w.touched = SystemClock.uptimeMillis(); soon(IDLE_MS) { tick(w) } }
            return false
        } catch (x: Throwable) {
            log("could not store a save (try ${w.tries + 1})", x)
            if (w.tries++ == 0) w.since = SystemClock.uptimeMillis()
            if (w.tries == 1) tell(if (noRoom(x)) "No room for what you saved. Free some space: Vault keeps trying for 20 minutes." else "What you saved can't be stored yet. Vault keeps trying for 20 minutes.")
            if (SystemClock.uptimeMillis() - w.since > TRIES * RETRY_MS) { w.tries = 0; tell("What you saved could not be stored. The file is as it was."); return true }
            val me = ++turns
            w.retrying = me
            soon(RETRY_MS) { if (w.retrying == me) retry(w) }
            return false
        }
    }

    private fun place(w: Work, s: Stamp) { if (w.turnFor?.same(s) != true) { w.turn = ++turns; w.turnFor = s } }

    private fun retry(w: Work) {
        if (w.retrying == 0L) return
        w.retrying = 0L
        // Still open somewhere, it goes on being watched; else that was all, and it can end once it is stored.
        if (w.told == w.handed && (w.shut >= w.handed || !w.alive())) end(w) else keep(w, w.starved || w.cut == true)
    }

    private fun noRoom(x: Throwable): Boolean =
        generateSequence(x) { it.cause }.take(5).any { it is NoSpaceException || it is ErrnoException && it.errno == OsConstants.ENOSPC || it.message.orEmpty().contains("ENOSPC") }

    /** True when the file was saved by someone else since [w] was made from it (or, a whole version, since it was first tried): stored in its place, [w] would undo that. */
    private fun overtaken(w: Work): Boolean {
        if (w.whole) return (newest[w.code]?.turn ?: 0L) > w.turn
        if (w.passed || saves.waiting(w.code).let { it != null && it.time != w.putAt }) return true
        val v = app.vault ?: return false
        val now = saves.origin(v, w.code)?.let { v.find(it) } ?: return false
        return now.blob != w.blob
    }

    private fun store(w: Work, s: Stamp, unfinished: Boolean) = synchronized(STORE) {
        val v = app.vault
        // One that waits although Vault is open is older than this one: in first, if it can be.
        if (v != null && saves.waiting(w.code) != null) deliver(v, w.code, now = true)
        val other = !unfinished && overtaken(w)
        // The same app saved the whole file again since: as in any folder, only the last one is left.
        if (other && w.whole && newest[w.code].let { it != null && it.whole && it.uid == w.uid }) return@synchronized
        val now = System.currentTimeMillis()
        val o = v?.let { saves.origin(it, w.code) }
        var why = if (v == null) "Vault is locked. What you saved is kept, and goes in when you open it." else "The encrypted folder is locked. What you saved is kept, and goes in when you open it."
        if (o != null) try {
            if (unfinished || other) {
                v.saveBeside(o, w.input(s), s.size, now, unfinished)
                tell(if (other) "Another app saved this file too. This version is next to it, as \"other save\"."
                    else "The other app stopped while saving. The file is as it was; what it wrote is next to it.")
            } else {
                w.blob = saves.store(v, w.code, s.size, now) { w.input(s) }.blob
                counts(w)
                w.said = false
            }
            return@synchronized
        } catch (x: StillWritten) {
            throw x
        } catch (x: Throwable) {
            log("a save can't go into the vault now, so it is kept", x)
            why = if (noRoom(x)) "No room in Vault for what you saved. It is kept, and goes in when there is room." else "What you saved can't go into Vault right now. It is kept and tried again."
        }
        if (v != null && o == null && saves.gone(v, w.code)) return@synchronized tell("The encrypted folder of this file is gone. What you saved could not be stored.")
        saves.put(w.code, w.input(s), s.size, now, if (unfinished) SaveBox.Kind.UNFINISHED else if (other) SaveBox.Kind.OTHER else SaveBox.Kind.WHOLE)
        if (!unfinished && !other) { w.putAt = now; counts(w) }
        if (!w.said) tell(why)
        w.said = true
        if (o != null) again()
    }

    /** What is in [w] is the file now, or waits to be: older ones that are tried again later, and what other apps change in place, are not any more. */
    private fun counts(w: Work) {
        newest[w.code] = Last(w.turn, w.uid, w.whole)
        for (x in works) if (x !== w && !x.whole && x.code == w.code) x.passed = true
    }

    // ------------------------------------------------------------ what was saved while Vault was locked

    /** Which open vault was told of trouble, how often it was tried since, and when each save that waits was last tried. All under [STORE]. */
    private var troubled = 0
    private var retries = 0
    private var retrying = false
    private val tried = HashMap<String, Long>()

    /**
     * Puts in what waited for the vault [v], or for an encrypted folder that is open now ([only]: what waited for that address). Not on the main
     * thread; before Tj sees what is there. What could not go in a moment ago is left for later, unless it has to be [now].
     */
    fun deliver(v: Vault, only: String? = null, now: Boolean = false) {
        if (only != null && saves.nothingWaits()) return
        // Whatever is wrong here, the vault opens.
        runCatching { synchronized(STORE) {
            // Asked in here: a save that was being kept when Vault was opened is there now.
            if (saves.nothingWaits() && saves.cutOff().isEmpty()) return@synchronized
            val at = SystemClock.uptimeMillis()
            val me = System.identityHashCode(v)
            if (troubled != me) { troubled = me; retries = 0; tried.clear() }
            var why: Throwable? = null
            var skipped = false
            val got = saves.deliver(v, { l -> (only == null || l.code == only) && (now || tried[l.file.name].let { it == null || at - it >= RETRY_MS - DEAD_MS }).also { if (!it) skipped = true } }) { l, x ->
                tried[l.file.name] = at
                why = x
                log("a save that waited can't go in", x)
            }
            // An app may still have the file open that it saved while Vault was locked: what it saves next takes the place of that. Any other one's does not.
            for (d in got) if (!d.beside) d.stored?.let { e -> for (w in works) if (w.code == d.code && !w.whole) { if (w.putAt == d.time) w.blob = e.blob else w.passed = true } }
            if (only == null) {
                val good = got.count { !it.damaged }
                if (good > 0) tell(if (good == 1) "The file you saved while Vault was locked is in now." else "$good files you saved while Vault was locked are in now.")
                if (app.vault === v) for (c in saves.cutOff()) saves.origin(v, c)?.let { o ->
                    saves.cutOffTold(c)
                    named("Vault was ended while another app was changing \"${(v.find(o)?.path ?: o.path).substringAfterLast('/')}\". Look whether the last change is there.")
                }
            }
            got.firstOrNull { it.damaged }?.let { named("What was saved to \"${it.name}\" while it was locked is damaged. The file is as it was.") }
            why?.let {
                if (retries == 0) tell(if (noRoom(it)) "No room for what was saved while Vault was locked. Free some space: Vault tries again." else "Something saved while Vault was locked can't be stored yet. It is kept and tried again.")
            }
            if (why != null || skipped) again()
            if (saves.nothingWaits()) retries = 0
        } }.onFailure { log("what waited could not be looked through", it) }
    }

    /** Vault is open and something waits all the same: tried again in a while. */
    private fun again() {
        if (retrying || retries >= TRIES) return
        retrying = true
        soon(RETRY_MS * minOf(++retries, 10)) { synchronized(STORE) { retrying = false }; app.vault?.let { deliver(it) } }
    }

    /** At the start of the app: notes and half-written files nobody needs any more. */
    fun tidy() { synchronized(STORE) { runCatching { saves.tidy() } } }

    /** Can be shown over another app, so no message with the name of a file. */
    private fun tell(what: String) { app.main.post { Toast.makeText(app, what, Toast.LENGTH_LONG).show() } }

    /** One with a name: only while Vault is open and in front, and gone when it locks ([hush]). */
    private fun named(what: String, tries: Int = 10) {
        app.main.postDelayed({
            if (app.vault != null && app.onScreen) toast = Toast.makeText(app, what, Toast.LENGTH_LONG).apply { show() }
            else if (tries > 0) named(what, tries - 1) // Vault is just being opened
        }, 300)
    }
    private var toast: Toast? = null
    fun hush() { toast?.cancel(); toast = null }
}
