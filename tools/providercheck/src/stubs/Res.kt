package android.content.res
class AssetFileDescriptor(val pfd: android.os.ParcelFileDescriptor, val off: Long, val len: Long) { companion object { const val UNKNOWN_LENGTH = -1L } }
