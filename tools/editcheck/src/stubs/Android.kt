@file:Suppress("unused", "UNUSED_PARAMETER", "MayBeConstant")
package android.os

import android.system.ErrnoException
import java.io.Closeable
import java.io.File
import java.io.FileDescriptor
import java.io.FileNotFoundException
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption
import java.util.IdentityHashMap
import java.util.PriorityQueue

/** The clock and the message queues, turned by the test on its own thread. */
object Sched {
    class Task(val at: Long, val n: Long, val looper: Looper, val what: Runnable)
    var now = 10_000L
    private var n = 0L
    private var first = 0L
    val q = PriorityQueue<Task>(compareBy({ it.at }, { it.n }))
    var running: Looper? = null
    fun post(l: Looper, delay: Long, r: Runnable) { q.add(Task(now + maxOf(0, delay), ++n, l, r)) }
    /** What Android tells through a descriptor comes before every message that is due. */
    fun front(l: Looper, r: Runnable) { q.add(Task(Long.MIN_VALUE / 2 + first++, ++n, l, r)) }
    fun run(ms: Long = 0) {
        val end = now + ms
        while (true) {
            val t = q.peek() ?: break
            if (t.at > end) break
            q.poll()
            if (t.at > now) now = t.at
            running = t.looper
            try { t.what.run() } finally { running = null }
        }
        now = end
    }
    fun clear() { q.clear() }
}

class Looper(val name: String) {
    companion object {
        private val main = Looper("main")
        @JvmStatic fun getMainLooper() = main
        @JvmStatic fun myLooper(): Looper? = Sched.running
    }
}
class HandlerThread(name: String) { val looper = Looper(name); fun start() {} }
class Handler(val looper: Looper) {
    fun post(r: Runnable): Boolean { Sched.post(looper, 0, r); return true }
    fun postDelayed(r: Runnable, ms: Long): Boolean { Sched.post(looper, ms, r); return true }
    fun removeCallbacks(r: Runnable) {}
}
object SystemClock { @JvmStatic fun uptimeMillis() = Sched.now }
/** Each app has one process here. */
object Binder { var pid = 1000; @JvmStatic fun getCallingPid() = pid; @JvmStatic fun getCallingUid() = 10_000 + pid }

/** The numbers of open files, as the kernel has them: which file a descriptor is, and who watches it. */
object Kernel {
    val channels = IdentityHashMap<FileDescriptor, FileChannel>()
    val watchers = ArrayList<Pair<Any, FileObserver>>()
    val dead = HashSet<Int>()
    fun keyOf(path: String): Any = java.nio.file.Files.readAttributes(java.nio.file.Path.of(path), "unix:ino,dev").let { it["ino"].toString() + "/" + it["dev"] }
    fun tell(key: Any, event: Int) { for ((k, o) in watchers.toList()) if (k == key && o.mask and event != 0) o.onEvent(event, null) }
}

abstract class FileObserver(private val path: String, val mask: Int) {
    companion object { const val CLOSE_WRITE = 8; const val MODIFY = 2 }
    abstract fun onEvent(event: Int, path: String?)
    fun startWatching() { Kernel.watchers.add(Kernel.keyOf(path) to this) }
    fun stopWatching() { Kernel.watchers.removeAll { it.second === this } }
}

class ParcelFileDescriptor private constructor(val channel: FileChannel, private val raf: Closeable, private val number: Int, private val key: Any, private val writes: Boolean, private val h: Handler?, private val l: ((IOException?) -> Unit)?) : Closeable {
    fun interface OnCloseListener { fun onClose(e: IOException?) }
    class FileDescriptorDetachedException : IOException("Remote side is detached")

    val fileDescriptor = FileDescriptor().also { Kernel.channels[it] = channel; android.system.Os.numbers[it] = number }
    val fd: Int get() = number
    val statSize: Long get() = channel.size()
    private var closed = false
    private var taken = false

    private fun status(x: IOException?) { if (l != null) Sched.front(h!!.looper) { l.invoke(x) } }
    private var gone = false
    private fun really() { if (gone) return; gone = true; channel.close(); raf.close(); if (writes) Kernel.tell(key, FileObserver.CLOSE_WRITE) }
    private fun end(x: IOException?) { if (closed) return; closed = true; status(x); really() }

    // ---- what the other app does with it
    override fun close() = end(null)
    fun closeWithError(m: String) = end(IOException("Remote error: $m"))
    /** The app is killed with this open. */
    fun die() { if (taken) really() else end(IOException("Remote side is dead")) }
    /** Taken out of Android's wrapper: from here on only [reallyClose] (or [die]) ends it. */
    fun detachFd(): Int { taken = true; closed = true; status(FileDescriptorDetachedException()); return number }
    fun reallyClose() = really()
    fun write(pos: Long, b: ByteArray) { val bb = java.nio.ByteBuffer.wrap(b); var p = pos; while (bb.hasRemaining()) p += channel.write(bb, p); Kernel.tell(key, FileObserver.MODIFY) }
    fun truncate(n: Long) { channel.truncate(n); Kernel.tell(key, FileObserver.MODIFY) }
    fun readAll(): ByteArray { val b = java.nio.ByteBuffer.allocate(channel.size().toInt()); while (b.hasRemaining()) if (channel.read(b, b.position().toLong()) < 0) break; return b.array() }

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
    }
}
