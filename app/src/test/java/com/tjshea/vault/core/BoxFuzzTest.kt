package com.tjshea.vault.core

import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.random.Random

/** Long random mixes of everything that can be done with encrypted and normal folders, with cuts and errors thrown in. */
class BoxFuzzTest : BoxCutBase() {
    private class Run(val seed: Int) {
        val rnd = Random(seed)
        val log = ArrayList<String>()
        var disk = base.copy()
        var store = CutStore(disk)
        lateinit var v: Vault
        /** Contents that must be there, by a name for the log; and all that may be. */
        val must = LinkedHashMap<String, ByteArray>().also { it.putAll(files.filterValues { c -> c.isNotEmpty() }) }
        val known = ArrayList<ByteArray>(files.values)
        /** After a power cut or an error what was deleted may be back, so counts are only compared before the first one. */
        var clean = true
        var serial = 0

        fun fail(what: String): Nothing = throw AssertionError("seed $seed: $what\n  " + log.takeLast(30).joinToString("\n  "))
        fun reopen(cache: ByteArray? = null) {
            store = CutStore(disk)
            v = Vault.openWithKeys(store, keys, cache)
            v.unlock()
        }

        fun check(v: Vault, where: String): Map<String, ByteArray> {
            val now = try { v.filesNow() } catch (t: Throwable) { fail("$where: a file cannot be read: $t") }
            for ((n, c) in must) if (now.values.none { it.contentEquals(c) }) fail("$where: LOST $n; there are ${now.keys}")
            for ((p, c) in now) if (known.none { it.contentEquals(c) }) fail("$where: wrong bytes in $p")
            if (v.unreadable > 0 || v.boxes.orphans > 0 || v.boxes.list().any { it.unreadable > 0 }) fail("$where: unreadable files")
            for (e in v.descendants("")) { val over = v.boxes.over(e.path); if (over == null && e.box != null) fail("$where: ${e.path} is not under its folder"); if (e.box != null && e.box !== over) fail("$where: ${e.path} is under another folder") }
            return now
        }

        fun step() {
            val all = v.descendants("")
            val fs = all.filter { !it.isDir }; val ds = all.filter { it.isDir && !it.isBox } ; val bs = v.boxes.list()
            fun <T> any(l: List<T>): T? = if (l.isEmpty()) null else l[rnd.nextInt(l.size)]
            val dirs = listOf("") + all.filter { it.isDir }.map { it.path }
            val name = "n${++serial}"
            val op: Pair<String, () -> Unit> = when (rnd.nextInt(20)) {
                0, 1, 2 -> { val d = any(dirs)!!; val c = Random(seed * 1000 + serial).nextBytes(if (rnd.nextInt(4) == 0) 60_000 + rnd.nextInt(80_000) else 1 + rnd.nextInt(3000)); "add $d/$name ${c.size}" to { known.add(c); v.importStream(d, name, ByteArrayInputStream(c), c.size.toLong(), serial.toLong()); must["$d/$name"] = c } }
                3 -> { val d = any(dirs)!!; "mkdir $d/$name" to { v.mkdir(d, name) } }
                4, 5, 6 -> { val e = any(all) ?: return; val d = any(dirs)!!; "move ${e.path} -> $d" to { v.move(listOf(e.path), d) } }
                7 -> { val e = any(all) ?: return; val d = any(dirs)!!; "copy ${e.path} -> $d" to { v.copy(listOf(e.path), d) } }
                8, 9 -> { val e = any(all) ?: return; "rename ${e.path} -> $name" to { v.rename(e.path, name) } }
                10 -> { val e = any(fs) ?: return; "delete ${e.path}" to { val c = v.bytes(e); must.values.removeAll { it.contentEquals(c) }; v.delete(listOf(e.path)) } }
                11, 12 -> { val d = any(ds) ?: return; "encrypt ${d.path}" to { v.boxes.encryptRest(v.boxes.convert(d.path, PW.toCharArray(), PW.toCharArray())).let { if (!it.finished) throw IOException("${it.failed}") } } }
                13, 14 -> { val b = any(bs) ?: return; "turn off ${b.path}" to { v.boxes.turnOff(b).let { if (!it.finished) throw IOException("${it.failed}") } } }
                15 -> { val b = any(bs) ?: return; "finish ${b.path}" to { v.boxes.encryptRest(b).let { if (!it.finished) throw IOException("${it.failed}") } } }
                16 -> { val b = any(bs) ?: return; "password of ${b.path}" to { val to = listOf(PW, PW2, NEW)[rnd.nextInt(3)].toCharArray(); if (listOf(PW, PW2, NEW).none { v.boxes.changePassword(b, it.toCharArray(), to, to) }) throw AssertionError("no password") } }
                17 -> { val b = any(bs) ?: return; "lock and open ${b.path}" to { v.boxes.close(b); if (v.descendants(b.path).isNotEmpty()) throw AssertionError("still listed"); v.unlock() } }
                18 -> { val d = any(dirs)!!; "new encrypted $d/$name" to { v.boxes.create(d, name, NEW.toCharArray(), NEW.toCharArray()) } }
                else -> "open again" to { val c = v.cacheBytes(); v.boxes.closeAll(); reopen(if (rnd.nextBoolean()) c else null) }
            }
            log.add(op.first)
            store.steps = 0
            store.fault = if (rnd.nextInt(4) == 0) CutStore.Fault.values()[1 + rnd.nextInt(3)] else CutStore.Fault.NONE
            store.at = 1 + rnd.nextInt(40)
            val s = store
            val t = runCatching { op.second() }.exceptionOrNull()
            if (t != null && t !is IOException) fail("${op.first}: $t")
            if (t != null) log.add("   -> ${t.message}")
            if (s.hit && s.fault != CutStore.Fault.NONE) {
                log.add("   ${s.fault} at ${s.at}")
                clean = false
                if (s.fault == CutStore.Fault.CUT) {
                    val how = MemDisk.After.values()[rnd.nextInt(4)]
                    log.add("   $how")
                    disk = disk.after(how, rnd)
                    if (rnd.nextBoolean()) disk.age()
                    // A copy that was not reported as done may be lost, and one that was being deleted may be there.
                    reopen()
                } else { s.fault = CutStore.Fault.NONE; s.at = 0; store = CutStore(disk); val c = v.cacheBytes(); check(v, "after ${op.first}, still open"); v.boxes.closeAll(); reopen(c) }
            } else s.fault = CutStore.Fault.NONE
            // Normal files have reached the disk by the time the next thing is done (the real store sees to that at each rename).
            // Those of encrypted folders get no such help: they must be safe when the operation says that it is done.
            for (f in disk.live()) if (!BoxFile.looksLike(f.data) && !BoxRecord.looksLike(f.data)) { f.sureName = f.name; f.sureData = f.data.copyOf() }
            val now = check(v, "after ${op.first}")
            // What is shown is what a fresh look at the disk finds.
            val w = Vault.openWithKeys(CutStore(disk.copy()), keys, if (rnd.nextBoolean()) v.cacheBytes() else null).also { it.unlock() }
            val then = check(w, "after ${op.first}, opened again")
            if (v.boxes.list().all { v.boxes.ready(it) } && w.boxes.list().all { w.boxes.ready(it) }) {
                if (now.size != then.size || now.values.map { it.contentHashCode() }.sorted() != then.values.map { it.contentHashCode() }.sorted()) fail("after ${op.first}: shown ${now.keys.sorted()}, on the disk ${then.keys.sorted()}")
                if (clean) { val a = v.descendants("").filter { it.blob != null || it.isBox }.map { it.path }.sorted(); val b = w.descendants("").filter { it.blob != null || it.isBox }.map { it.path }.sorted(); if (a != b) fail("after ${op.first}: shown $a, on the disk $b") }
            }
        }
    }

    @Test fun randomMixes() {
        val n = (System.getProperty("vault.fuzz") ?: "120").toInt()
        val from = (System.getProperty("vault.fuzzFrom") ?: "1").toInt()
        for (seed in from until from + n) {
            val r = Run(seed)
            r.reopen()
            repeat(25) { r.step() }
        }
    }

    /** One thread works in a folder while another keeps locking and opening it, and a third lists and reads. */
    @Test fun lockingWhileOthersWork() {
        val disk = base.copy()
        val v = Vault.openWithKeys(CutStore(disk), keys); v.unlock()
        val b = v.box("Money")
        val stop = AtomicBoolean(); val wrong = AtomicReference<Throwable>()
        val added = java.util.Collections.synchronizedMap(HashMap<String, ByteArray>())
        fun thread(f: () -> Unit) = Thread { try { while (!stop.get()) f() } catch (t: Throwable) { wrong.compareAndSet(null, t) } }
        var i = 0
        val worker = thread {
            if (added.size >= 250) { Thread.sleep(5); return@thread }
            val c = Random(9000 + i).nextBytes(100_000); val n = "w${i++}"
            try { val e = v.importStream("Money", n, ByteArrayInputStream(c), c.size.toLong(), 1); added[e.path] = c; if (i % 3 == 0) v.rename(e.path, "r$n").also { added.remove(e.path); added[it] = c } }
            catch (_: CancelledException) {} catch (_: BoxLockedException) {} catch (e: IOException) { if (e.message !in listOf("It is gone")) throw e }
        }
        val locker = thread { Thread.sleep(3); v.boxes.close(b); if (v.descendants("Money").isNotEmpty()) throw AssertionError("listed while locked: ${v.descendants("Money").map { it.path }}"); if (!v.boxes.open(b, PW.toCharArray())) throw AssertionError("did not open") }
        val looker = thread {
            for (e in v.descendants("")) if (!e.isDir) try {
                val got = v.bytes(e); if (e.path == "Money/tax.pdf" && !got.contentEquals(files["Money/tax.pdf"]!!)) throw AssertionError("wrong bytes")
            } catch (_: BoxLockedException) {} catch (x: IOException) { if (x.message?.contains("missing") != true) throw x }
        }
        val ts = listOf(worker, locker, looker); ts.forEach { it.start() }
        Thread.sleep(4000); stop.set(true); ts.forEach { it.join() }
        wrong.get()?.let { throw AssertionError("$it", it) }
        v.boxes.close(b); v.boxes.open(b, PW.toCharArray())
        val now = v.filesNow()
        for ((p, c) in files + added) if (now.values.none { it.contentEquals(c) }) throw AssertionError("LOST $p")
        if (disk.live().any { it.name.startsWith(BlobStore.TEMP_PREFIX) }) throw AssertionError("unfinished files are left")
        println("locked and opened while ${added.size} files were stored")
    }
}
