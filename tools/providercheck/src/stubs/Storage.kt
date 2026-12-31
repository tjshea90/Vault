@file:Suppress("unused", "UNUSED_PARAMETER")
package android.os.storage
import android.os.*
class StorageManager {
    /** Reads all of it at once and hands over a file of its own with that. */
    fun openProxyFileDescriptor(mode: Int, cb: ProxyFileDescriptorCallback, h: Handler): ParcelFileDescriptor {
        val n = cb.onGetSize(); val b = ByteArray(n.toInt()); if (n > 0) cb.onRead(0, b.size, b); cb.onRelease()
        val f = java.io.File.createTempFile("proxy", ".bin"); f.writeBytes(b)
        return ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY).also { f.delete() }
    }
}
