@file:Suppress("unused", "UNUSED_PARAMETER")
package android.database
interface Cursor { val rows: List<Map<String, Any?>> }
class MatrixCursor(val cols: Array<out String>) : Cursor {
    override val rows = ArrayList<HashMap<String, Any?>>()
    fun newRow(): RowBuilder { val m = HashMap<String, Any?>(); rows.add(m); return RowBuilder(m) }
    fun setNotificationUri(c: android.content.ContentResolver, u: android.net.Uri) {}
    class RowBuilder(private val m: HashMap<String, Any?>) { fun add(c: String, v: Any?): RowBuilder { m[c] = v; return this } }
}
