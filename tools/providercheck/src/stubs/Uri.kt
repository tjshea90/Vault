package android.net
data class Uri(val kind: String, val id: String) { companion object { @JvmStatic fun parse(s: String) = Uri("parsed", s) } }
