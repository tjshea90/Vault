@file:Suppress("unused", "UNUSED_PARAMETER", "MayBeConstant")
package android.os

import java.io.Closeable
import java.io.File
import java.io.FileDescriptor
import java.io.FileNotFoundException
import java.io.IOException
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.io.RandomAccessFile
import java.nio.channels.FileChannel
import java.util.Collections
import java.util.IdentityHashMap
import java.util.PriorityQueue

/** The clock and the message queues: turned by the test on its own thread, or (real) with threads and the time of day. */
object Sched {
    @Volatile var real = false
    class Task(val at: Long, val n: Long, val looper: Looper, val what: Runnable)
    var now = 10_000L
    private var n = 0L
    private var first = 0L
    val q = PriorityQueue<Task>(compareBy({ it.at }, { it.n }))
    var running: Looper? = null
    fun time() = if (real) System.nanoTime() / 1_000_000 else now
    fun post(l: Looper, delay: Long, r: Runnable) { if (real) l.put(time() + maxOf(0, delay), r) else synchronized(q) { q.add(Task(now + maxOf(0, delay), ++n, l, r)) } }
    /** What Android tells through a descriptor comes before every message that is due. */
    fun front(l: Looper, r: Runnable) { if (real) l.put(Long.MIN_VALUE / 2 + synchronized(this) { first++ }, r) else synchronized(q) { q.add(Task(Long.MIN_VALUE / 2 + first++, ++n, l, r)) } }
    fun run(ms: Long = 0) {
        if (real) { Thread.sleep(ms); return }
        val end = now + ms
        while (true) {
            val t = synchronized(q) { q.peek()?.takeIf { it.at <= end }?.also { q.poll() } } ?: break
            if (t.at > now) now = t.at
            running = t.looper
            try { t.what.run() } finally { running = null }
        }
        now = end
    }
    fun clear() { synchronized(q) { q.clear() } }
}

class Looper(val name: String) {
    private val lock = Object()
    private var n = 0L
    private val q = PriorityQueue<Sched.Task>(compareBy({ it.at }, { it.n }))
    @Volatile var thread: Thread? = null
    @Volatile var died: Throwable? = null
    fun put(at: Long, r: Runnable) { synchronized(lock) { q.add(Sched.Task(at, ++n, this, r)); lock.notifyAll(); if (thread == null) start() } }
    fun size() = synchronized(lock) { q.size }
    @Volatile var busy = false
    fun start() {
        if (thread != null) return
        thread = Thread({
            mine.set(this)
            while (true) {
                val t = synchronized(lock) {
                    var x: Sched.Task? = null
                    while (x == null) {
                        val h = q.peek(); val now = Sched.time()
                        if (h == null) lock.wait() else if (h.at > now) lock.wait(h.at - now) else { x = q.poll(); busy = true }
                    }
                    x!!
                }
                try { t.what.run() } catch (e: Throwable) { died = e; println("LOOPER $name DIED: $e"); e.printStackTrace(System.out); break } finally { busy = false }
            }
        }, name).apply { isDaemon = true; start() }
    }
    companion object {
        private val mine = ThreadLocal<Looper?>()
        private val main = Looper("main")
        @JvmStatic fun getMainLooper() = main
        @JvmStatic fun myLooper(): Looper? = if (Sched.real) mine.get() else Sched.running
    }
}
class HandlerThread(val name: String) { val looper = Looper(name); fun start() { if (Sched.real) looper.start() } }
class Handler(val looper: Looper) {
    fun post(r: Runnable): Boolean { Sched.post(looper, 0, r); return true }
    fun postDelayed(r: Runnable, ms: Long): Boolean { Sched.post(looper, ms, r); return true }
    fun removeCallbacks(r: Runnable) {}
}
object SystemClock { @JvmStatic fun uptimeMillis() = Sched.time() }
/** Each app has one process here. */
object Binder {
    private val mine = ThreadLocal<Int?>()
    private var one = 1000
    var pid: Int get() = mine.get() ?: one; set(v) { if (Sched.real) mine.set(v) else one = v }
    @JvmStatic fun getCallingPid() = pid
    @JvmStatic fun getCallingUid() = 10_000 + pid
}

/** The numbers of open files, as the kernel has them: which file a descriptor is, and who watches it. */
object Kernel {
    val channels: MutableMap<FileDescriptor, FileChannel> = Collections.synchronizedMap(IdentityHashMap())
    val watchers = java.util.concurrent.CopyOnWriteArrayList<Pair<Any, FileObserver>>()
    val dead: MutableSet<Int> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    /** Android has one thread for all of them. */
    val observer = Looper("FileObserver")
    fun keyOf(path: String): Any = java.nio.file.Files.readAttributes(java.nio.file.Path.of(path), "unix:ino,dev").let { it["ino"].toString() + "/" + it["dev"] }
    fun tell(key: Any, event: Int) { for ((k, o) in watchers) if (k == key && o.mask and event != 0) { if (Sched.real) observer.put(Sched.time(), Runnable { if (watchers.any { it.second === o }) o.onEvent(event, null) }) else o.onEvent(event, null) } }
}

abstract class FileObserver(private val path: String, val mask: Int) {
    companion object { const val CLOSE_WRITE = 8; const val MODIFY = 2 }
    abstract fun onEvent(event: Int, path: String?)
    fun startWatching() { Kernel.watchers.add(Kernel.keyOf(path) to this) }
    fun stopWatching() { Kernel.watchers.removeIf { it.second === this } }
}

class ParcelFileDescriptor private constructor(private val ch: FileChannel?, private val raf: Closeable?, private val number: Int, private val key: Any?, private val writes: Boolean, private val h: Handler?, private val l: ((IOException?) -> Unit)?,
        private val pin: PipedInputStream? = null, private val pout: PipedOutputStream? = null, private val word: Array<String?>? = null) : Closeable {
    fun interface OnCloseListener { fun onClose(e: IOException?) }
    class FileDescriptorDetachedException : IOException("Remote side is detached")

    val channel: FileChannel get() = ch!!
    val fileDescriptor = FileDescriptor().also { if (ch != null) { Kernel.channels[it] = ch; synchronized(android.system.Os.numbers) { android.system.Os.numbers[it] = number } } }
    val fd: Int get() = number
    val statSize: Long get() = channel.size()
    private var closed = false
    private var taken = false

    private fun status(x: IOException?) { if (l != null) Sched.front(h!!.looper) { l.invoke(x) } }
    private var gone = false
    private fun really() { if (gone) return; gone = true; Kernel.channels.remove(fileDescriptor); synchronized(android.system.Os.numbers) { android.system.Os.numbers.remove(fileDescriptor) }; ch?.close(); raf?.close(); if (writes) Kernel.tell(key!!, FileObserver.CLOSE_WRITE) }
    private fun end(x: IOException?) {
        if (closed) return; closed = true
        if (word != null) { if (pout != null) { synchronized(word) { word[0] = if (x == null) "" else x.message }; pout.close() } else pin!!.close(); return }
        status(x); really()
    }

    // ---- what the other app does with it
    @Synchronized override fun close() = end(null)
    @Synchronized fun closeWithError(m: String) = end(IOException("Remote error: $m"))
    /** The app is killed with this open. */
    @Synchronized fun die() { if (taken) really() else end(IOException("Remote side is dead")) }
    /** Taken out of Android's wrapper: from here on only [reallyClose] (or [die]) ends it. */
    @Synchronized fun detachFd(): Int { taken = true; closed = true; status(FileDescriptorDetachedException()); return number }
    @Synchronized fun reallyClose() = really()
    fun write(pos: Long, b: ByteArray) { if (pout != null) { pout.write(b); return }; val bb = java.nio.ByteBuffer.wrap(b); var p = pos; while (bb.hasRemaining()) p += channel.write(bb, p); Kernel.tell(key!!, FileObserver.MODIFY) }
    fun truncate(n: Long) { channel.truncate(n); Kernel.tell(key!!, FileObserver.MODIFY) }
    fun readAll(): ByteArray { val b = java.nio.ByteBuffer.allocate(channel.size().toInt()); while (b.hasRemaining()) if (channel.read(b, b.position().toLong()) < 0) break; return b.array() }
    fun size() = channel.size()
    fun checkError() { val m = synchronized(word!!) { word[0] }; if (m == null) throw IOException("Remote side is dead"); if (m.isNotEmpty()) throw IOException(m) }

    class AutoCloseInputStream(private val p: ParcelFileDescriptor) : java.io.FilterInputStream(p.pin) { override fun close() { p.close() } }
    class AutoCloseOutputStream(private val p: ParcelFileDescriptor) : java.io.FilterOutputStream(p.pout) { override fun close() { p.close() } }

    companion object {
        const val MODE_READ_ONLY = 0x10000000
        const val MODE_WRITE_ONLY = 0x20000000
        const val MODE_READ_WRITE = 0x30000000
        const val MODE_CREATE = 0x08000000
        const val MODE_TRUNCATE = 0x04000000
        const val MODE_APPEND = 0x02000000
        @JvmStatic fun parseMode(m: String): Int {
            var r = when { m.startsWith("rw") -> MODE_READ_WRITE or MODE_CREATE; m.startsWith("w") -> MODE_WRITE_ONLY or MODE_CREATE; m == "r" -> MODE_READ_ONLY; else -> throw IllegalArgumentException("Bad mode: $m") }
            if ('t' in m) r = r or MODE_TRUNCATE
            if ('a' in m) r = r or MODE_APPEND
            return r
        }
        @JvmStatic fun open(f: File, mode: Int): ParcelFileDescriptor = open(f, mode, null, null)
        fun open(f: File, mode: Int, h: Handler?, l: ((IOException?) -> Unit)?): ParcelFileDescriptor {
            val how = mode and MODE_READ_WRITE
            if (mode and MODE_CREATE != 0 && !f.path.startsWith("/proc/")) f.createNewFile()
            if (!f.exists()) throw FileNotFoundException(f.path)
            val key = Kernel.keyOf(f.path)
            val raf = RandomAccessFile(f, if (how == MODE_READ_ONLY) "r" else "rw")
            if (mode and MODE_TRUNCATE != 0) raf.setLength(0)
            val n = FileDescriptor::class.java.getDeclaredField("fd").apply { isAccessible = true }.getInt(raf.fd)
            return ParcelFileDescriptor(raf.channel, raf, n, key, how != MODE_READ_ONLY, h, l)
        }
        @JvmStatic fun createReliablePipe(): Array<ParcelFileDescriptor> {
            val i = PipedInputStream(1 shl 16); val o = PipedOutputStream(i); val w = arrayOfNulls<String>(1)
            return arrayOf(ParcelFileDescriptor(null, null, -1, null, false, null, null, i, null, w), ParcelFileDescriptor(null, null, -1, null, false, null, null, null, o, w))
        }
        @JvmStatic fun createPipe() = createReliablePipe()
    }
}
