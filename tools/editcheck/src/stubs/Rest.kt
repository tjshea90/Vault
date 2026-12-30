@file:Suppress("unused", "UNUSED_PARAMETER")
package android.util

object Log {
    @JvmStatic fun w(t: String, m: String, x: Throwable? = null): Int { println("      [log] $m${if (x != null) ": $x" else ""}"); return 0 }
    @JvmStatic fun e(t: String, m: String, x: Throwable? = null): Int { println("      [LOG ERROR] $m: $x"); x?.printStackTrace(System.out); return 0 }
}
