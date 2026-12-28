package com.tjshea.vault.core

import java.io.File
import java.nio.file.Files

/**
 * Empties a cache folder. It is only ever given the app's own private cache folder (see Traces.kt), and on top of
 * that it is built so that it cannot harm a vault: a link is removed as a link and never followed, and a folder that
 * holds a vault (its key file or its data folder), or has one somewhere inside, keeps that vault whole.
 */
object Wipe {
    /** Deletes everything inside [dir] but what is called [keep] ([dir] itself stays). Returns how many items could not be deleted. */
    fun empty(dir: File, keep: String? = null): Int {
        if (isLink(dir) || holdsVault(dir)) return 0
        var left = 0
        for (f in dir.listFiles().orEmpty()) if (f.name != keep && !remove(f)) left++
        return left
    }

    private fun remove(f: File): Boolean {
        if (!isLink(f) && f.isDirectory) {
            if (holdsVault(f)) return false
            for (c in f.listFiles().orEmpty()) remove(c)
        }
        return f.delete() // a folder that still holds something (a vault) is not deleted: delete() refuses it
    }

    private fun isLink(f: File): Boolean = Files.isSymbolicLink(f.toPath())

    private fun holdsVault(d: File): Boolean =
        File(d, KeyFile.NAME).exists() || File(d, KeyFile.NAME + ".new").exists() || File(d, BlobStore.DATA_DIR).exists()
}

/**
 * The names of half-written copies outside the vault (see Traces.Parts), one line each, kept while they are being
 * written. A plain list in a file of the app's own: nothing in it is read as anything but a list.
 */
class PartList(private val file: File) {
    fun all(): List<String> = synchronized(LOCK) {
        runCatching { if (file.isFile) file.readLines().filter { it.isNotEmpty() } else emptyList() }.getOrDefault(emptyList())
    }

    fun add(line: String) = synchronized(LOCK) { write(all() + line) }

    fun remove(line: String) = synchronized(LOCK) { write(all().filter { it != line }) }

    private fun write(lines: List<String>) {
        runCatching {
            if (lines.isEmpty()) file.delete()
            else {
                val tmp = File(file.path + ".tmp")
                tmp.writeText(lines.joinToString("\n", postfix = "\n"))
                if (!tmp.renameTo(file)) tmp.delete()
            }
        }
    }

    private companion object { val LOCK = Any() }
}
