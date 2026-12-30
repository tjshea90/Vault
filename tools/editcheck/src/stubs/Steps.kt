package com.tjshea.vault.core

import java.io.File
import java.io.FileOutputStream

/** Told before and after each step on the disk, so that a test can stop the world there. */
object Steps {
    @Volatile var hit: () -> Unit = {}
    /** No room for a save that has to wait (nor, with [notes], for a note). */
    @Volatile var full = false
    @Volatile var notes = false
}
internal fun File.stepRenameTo(to: File): Boolean { Steps.hit(); return renameTo(to).also { Steps.hit() } }
internal fun File.stepDelete(): Boolean { Steps.hit(); return delete().also { Steps.hit() } }
internal fun stepWrite(f: File): FileOutputStream { Steps.hit(); if (Steps.full && (f.parentFile.name == "late" || Steps.notes)) throw java.io.IOException("write failed: ENOSPC (No space left on device)"); return object : FileOutputStream(f) { override fun close() { Steps.hit(); super.close(); Steps.hit() } } }
