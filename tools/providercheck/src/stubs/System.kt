@file:Suppress("unused", "UNUSED_PARAMETER")
package android.system

import android.os.Kernel
import java.io.FileDescriptor
import java.nio.ByteBuffer

class ErrnoException(val f: String, @JvmField val errno: Int) : Exception("$f failed: errno $errno")
object OsConstants { const val ESRCH = 3; const val ENOSPC = 28; const val EPERM = 1; const val EACCES = 13; const val EIO = 5 }
class StructTimespec(@JvmField val tv_sec: Long, @JvmField val tv_nsec: Long)
class StructStat(@JvmField val st_size: Long, @JvmField val st_mtim: StructTimespec)
object Os {
    private fun ch(fd: FileDescriptor) = Kernel.channels[fd] ?: throw ErrnoException("unknown descriptor", 9)
    @JvmStatic fun pwrite(fd: FileDescriptor, b: ByteArray, off: Int, len: Int, pos: Long): Int = ch(fd).write(ByteBuffer.wrap(b, off, len), pos)
    @JvmStatic fun pread(fd: FileDescriptor, b: ByteArray, off: Int, len: Int, pos: Long): Int = maxOf(0, ch(fd).read(ByteBuffer.wrap(b, off, len), pos))
    @JvmStatic fun fdatasync(fd: FileDescriptor) { ch(fd).force(false) }
    @JvmStatic fun fstat(fd: FileDescriptor): StructStat {
        val n = synchronized(numbers) { numbers[fd] } ?: throw ErrnoException("no number", 9)
        val a = java.nio.file.Files.readAttributes(java.nio.file.Path.of("/proc/self/fd/$n"), "unix:size,lastModifiedTime")
        val t = (a["lastModifiedTime"] as java.nio.file.attribute.FileTime).toInstant()
        return StructStat(a["size"] as Long, StructTimespec(t.epochSecond, t.nano.toLong()))
    }
    val numbers = java.util.IdentityHashMap<FileDescriptor, Int>()
    @JvmStatic fun kill(pid: Int, sig: Int) { throw ErrnoException("kill", if (pid in Kernel.dead) OsConstants.ESRCH else OsConstants.EPERM) }
}
