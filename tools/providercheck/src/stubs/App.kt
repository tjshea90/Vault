@file:Suppress("unused", "UNUSED_PARAMETER")
package com.tjshea.vault
import com.tjshea.vault.core.Entry
import com.tjshea.vault.core.Vault
enum class Kind { FOLDER, IMAGE, VIDEO, AUDIO, DOC, ARCHIVE, OTHER }
object Files {
    fun knownExt(name: String) = name.substringAfterLast('.', "").lowercase().takeIf { it in setOf("txt", "pdf", "docx", "jpg", "mp4") } ?: ""
    fun ext(name: String) = name.substringAfterLast('.', "")
    fun mime(name: String) = when (knownExt(name)) { "txt" -> "text/plain"; "pdf" -> "application/pdf"; "jpg" -> "image/jpeg"; "mp4" -> "video/mp4"; else -> "application/octet-stream" }
    fun kind(name: String) = Kind.DOC
    fun sorted(l: List<Entry>, s: Int) = l.sortedBy { it.name }
}
object Settings { const val SORT_NAME = 0 }
object Thumbs { fun canHave(e: Entry) = false; fun jpeg(v: Vault, e: Entry): ByteArray? = null }
object R { object string { const val app_name = 1; const val x = 2 }; object mipmap { const val ic_launcher = 3 } }
