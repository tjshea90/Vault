@file:Suppress("unused", "UNUSED_PARAMETER")
package android.os
class CancellationSignal
abstract class ProxyFileDescriptorCallback { abstract fun onGetSize(): Long; abstract fun onRead(offset: Long, size: Int, data: ByteArray): Int; abstract fun onRelease() }
