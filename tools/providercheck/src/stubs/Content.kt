@file:Suppress("unused", "UNUSED_PARAMETER")
package android.content

import android.net.Uri

class ContentResolver { fun notifyChange(u: Uri, o: Any?) {}; fun notifyChange(u: Uri, o: Any?, b: Boolean) {} }
class Context {
    val contentResolver = ContentResolver()
    fun getString(i: Int) = "Vault"
    @Suppress("UNCHECKED_CAST") fun <T> getSystemService(c: Class<T>): T = c.getDeclaredConstructor().newInstance() as T
}
