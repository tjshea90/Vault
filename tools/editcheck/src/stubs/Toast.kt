@file:Suppress("unused", "UNUSED_PARAMETER")
package android.widget

class Toast private constructor(private val m: String) {
    fun show() { said.add(m); println("      [toast] $m") }
    fun cancel() {}
    companion object { const val LENGTH_LONG = 1; val said = ArrayList<String>(); @JvmStatic fun makeText(c: Any?, m: String, l: Int) = Toast(m) }
}
