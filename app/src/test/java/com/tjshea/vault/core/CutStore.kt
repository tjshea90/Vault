package com.tjshea.vault.core

import java.io.IOException
import kotlin.random.Random

/**
 * A vault folder in memory that can fail at any step, and knows what of it had really reached the disk. For proving
 * that no operation on an encrypted folder can lose a file, wherever it is cut off.
 */
class MemDisk {
    class F(var name: String, var data: ByteArray, var modified: Long) {
        /** What a power cut leaves for sure: the name and the bytes at the last sync; null when it was never synced. */
        var sureName: String? = null
        var sureData: ByteArray? = null
        var deleted = false
        fun copy() = F(name, data.copyOf(), modified).also { it.sureName = name; it.sureData = it.data.copyOf() }
    }
    val files = ArrayList<F>()
    var key: ByteArray? = null

    fun live(): List<F> = files.filter { !it.deleted }
    fun find(name: String): F? = files.firstOrNull { !it.deleted && it.name == name }

    /** The disk as it is, all of it safely stored. */
    fun copy() = MemDisk().also { d -> d.key = key; live().forEach { d.files.add(it.copy()) } }

    enum class After { KILLED, DELETES_LOST, RENAMES_LOST, MIXED }

    /**
     * What is found after the cut. KILLED: the app was killed, everything written is there. The others are power cuts:
     * what was not synced is lost, with the deletes undone, with the renames undone, or each file and page by itself as
     * [rnd] has it. Harsher than a real file system, which keeps the order of such changes.
     */
    fun after(how: After, rnd: Random): MemDisk {
        val d = MemDisk()
        d.key = key
        for (f in files) {
            if (how == After.KILLED) { if (!f.deleted) d.files.add(f.copy()); continue }
            val back = f.deleted && (how == After.DELETES_LOST || (how == After.MIXED && rnd.nextBoolean()))
            if (f.deleted && !back) continue
            val oldName = how == After.RENAMES_LOST || how == After.DELETES_LOST || (how == After.MIXED && rnd.nextBoolean())
            val name = if (oldName) f.sureName ?: continue else f.name // its creation never reached the disk
            val sure = f.sureData ?: ByteArray(0)
            val data = if (how == After.MIXED) ByteArray(if (rnd.nextBoolean()) f.data.size else sure.size).also { out ->
                var p = 0
                while (p < out.size) {
                    val e = minOf(p + 4096, out.size)
                    val from = if (rnd.nextBoolean()) f.data else sure
                    if (p < from.size) from.copyInto(out, p, p, minOf(e, from.size))
                    p = e
                }
            } else sure
            if (d.find(name) != null) continue
            d.files.add(F(name, data.copyOf(), f.modified).copy())
        }
        return d
    }

    /** As if more than an hour had passed: unfinished files are looked at then. */
    fun age() = files.forEach { it.modified -= 2 * 3600 * 1000L }
}

/** The app was killed or the power went: nothing works from here on. */
class CutOff : IOException("cut off")

class CutStore(val disk: MemDisk) : BlobStore {
    enum class Fault { NONE, CUT, ERROR, FULL }

    var fault = Fault.NONE
    /** The step at which it happens, counted from 1. */
    var at = 0
    var steps = 0
    private var dead = false
    private var full = false
    val hit: Boolean get() = steps >= at && fault != Fault.NONE
    override val label = "test"

    private enum class Do { OK, HALF, FAIL }

    /** One step that changes the disk. HALF: only half of a write arrives. */
    private fun step(writes: Boolean): Do {
        if (dead) throw CutOff()
        steps++
        if (full && writes) return Do.HALF
        if (steps != at) return Do.OK
        return when (fault) {
            Fault.NONE -> Do.OK
            Fault.CUT -> { dead = true; Do.HALF }
            Fault.ERROR -> Do.FAIL
            Fault.FULL -> { full = true; if (writes) Do.HALF else Do.OK }
        }
    }
    private fun fail(): Nothing { if (dead) throw CutOff(); throw IOException(if (full) "No space left on device" else "I/O error") }

    override fun list() = check { disk.live().filter { !it.name.startsWith(".") }.map { BlobInfo(it.name, it.data.size.toLong(), it.modified) } }
    override fun temps() = named(BlobStore.TEMP_PREFIX)
    override fun named(prefix: String) = check { disk.live().filter { BlobStore.isWorkingName(it.name, prefix) }.map { BlobInfo(it.name, it.data.size.toLong(), it.modified) } }
    private fun <T> check(f: () -> T): T { if (dead) throw CutOff(); return f() }

    override fun create(name: String): BlobOutput {
        if (step(true) != Do.OK) fail()
        if (disk.find(name) != null) throw IOException("$name exists")
        val f = MemDisk.F(name, ByteArray(0), System.currentTimeMillis())
        disk.files.add(f)
        return object : BlobOutput() {
            override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)
            override fun write(b: ByteArray, off: Int, len: Int) = put(f, f.data.size, b, off, len)
            override fun sync() = syncing(f)
        }
    }

    private fun put(f: MemDisk.F, pos: Int, b: ByteArray, off: Int, len: Int) {
        val r = step(true)
        val n = when (r) { Do.OK -> len; Do.HALF -> len / 2; Do.FAIL -> 0 }
        if (pos + n > f.data.size) f.data = f.data.copyOf(pos + n)
        System.arraycopy(b, off, f.data, pos, n)
        f.modified = System.currentTimeMillis()
        if (r != Do.OK) fail()
    }

    private fun syncing(f: MemDisk.F) {
        if (step(false) != Do.OK) fail()
        f.sureName = f.name; f.sureData = f.data.copyOf()
    }

    override fun openRead(name: String): RandomFile = open(name)
    override fun openReadWrite(name: String): RandomFile = open(name)
    private fun open(name: String): RandomFile {
        val f = check { disk.find(name) } ?: throw IOException("$name is missing")
        return object : RandomFile {
            override val length: Long get() = f.data.size.toLong()
            override fun read(pos: Long, buf: ByteArray, off: Int, len: Int): Int {
                if (dead) throw CutOff()
                if (pos >= f.data.size) return -1
                val n = minOf(len, f.data.size - pos.toInt())
                System.arraycopy(f.data, pos.toInt(), buf, off, n)
                return n
            }
            override fun write(pos: Long, buf: ByteArray, off: Int, len: Int) = put(f, pos.toInt(), buf, off, len)
            override fun sync() = syncing(f)
            override fun truncate(size: Long) { if (step(false) != Do.OK) fail(); f.data = f.data.copyOf(size.toInt()) }
            override fun close() {}
        }
    }

    override fun delete(name: String): Boolean {
        if (step(false) != Do.OK) { if (dead) throw CutOff(); return false }
        val f = disk.find(name) ?: return false
        f.deleted = true
        if (f.sureName == null) disk.files.remove(f)
        return true
    }

    override fun rename(from: String, to: String): Boolean {
        if (step(false) != Do.OK) { if (dead) throw CutOff(); return false }
        val f = disk.find(from) ?: return false
        if (disk.find(to) != null) return false
        f.name = to
        return true
    }

    override fun readKeyFile(): ByteArray? = check { disk.key }
    override fun writeKeyFile(bytes: ByteArray) { check { disk.key = bytes } }
    override fun freeSpace(): Long = if (full) 1L shl 40 else -1
}
