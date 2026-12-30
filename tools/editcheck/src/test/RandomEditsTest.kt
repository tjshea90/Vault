package com.tjshea.vault

import android.os.Binder
import android.os.Kernel
import android.os.ParcelFileDescriptor
import android.os.Sched
import android.widget.Toast
import com.tjshea.vault.core.*
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.io.PrintStream
import java.nio.file.Files
import kotlin.random.Random

/**
 * Random orders of everything that can happen to edited files: apps that save as a whole or in place, close, crash or hold; Tj who
 * renames, moves, deletes, locks and opens; all of it also in the middle of a store (at every step on the disk).
 */
class RandomEditsTest {
    private val pw = "a password".toCharArray()
    private class State(val last: String, val added: List<String>, val deleted: Boolean)

    private inner class Run(val seed: Int, val say: Boolean) {
        val rnd = Random(seed)
        val root: File = Files.createTempDirectory("rand").toFile()
        val dir = File(root, "vault")
        lateinit var v: Vault
        lateinit var keys: VaultKeys
        val log = ArrayList<String>()
        fun note(s: String) { log.add("${Sched.now}: $s"); if (say) { println("  ${Sched.now}: $s"); if (depth == 0 && System.getProperty("edit.addr") != null) println("        " + addresses()) } }
        fun addresses(): String = runCatching { val x = VaultApp.app.vault ?: return "locked"; fs.joinToString { f -> f.name + "->" + (Edits.saves.origin(x, f.code)?.let { o -> x.find(o)?.path ?: "(gone: ${o.path})" } ?: "no origin") } + " waiting " + Edits.saves.waiting().map { fs.first { f -> f.code == it.code }.name + (if (it.beside) ".u" else ".f") } }.getOrElse { "$it" }
        var depth = 0
        var hooks = false

        /** Between any two steps on the disk anything may happen that needs none of the locks held right now. */
        val kills = System.getProperty("edit.kills") != null
        fun maybeInBox() {}
        fun maybe() {
            if (!hooks || depth > 0 || rnd.nextInt(12) != 0) return
            if (Thread.holdsLock(v.opLock) || Thread.holdsLock(v.lock)) return
            depth++
            try { note("   (meanwhile)"); act(Thread.holdsLock(Edits.STORE)) } finally { depth-- }
        }
        // ---- Vault's process is killed: the disk as it is at that step is all that is left.
        var killIn = -1
        var killed = false
        var killedAt = 0L
        val snap = File(root, "snap")
        fun hit() { if (killIn > 0 && --killIn == 0) killNow() }
        fun killNow() {
            killed = true; hooks = false; killIn = -1; killedAt = Sched.now
            snap.deleteRecursively(); dir.copyRecursively(File(snap, "vault")); VaultApp.app.noBackupFilesDir.copyRecursively(File(snap, "nobackup"))
            // copyRecursively gives new dates; tidy() looks at the dates of the notes
            for (f in VaultApp.app.noBackupFilesDir.walk()) if (f.isFile) File(File(snap, "nobackup"), f.relativeTo(VaultApp.app.noBackupFilesDir).path).setLastModified(f.lastModified())
            note("*** VAULT IS KILLED ***" + (if (System.getProperty("edit.where") != null) Throwable().stackTrace.drop(2).filter { it.className.startsWith("com.tjshea") && it.fileName != "RandomEditsTest.kt" && it.fileName != "Steps.kt" }.take(9).joinToString("") { "\n            at " + it.fileName + ":" + it.lineNumber + " " + it.methodName } else ""))
        }
        /** What was closed properly in the step that the kill came in: stored or not, both are as promised (the known limit). */
        val inflight = ArrayList<Pair<F, String>>()
        private fun restart(before: List<State>) {
            // Android ends the apps that hold a file of a process that died.
            for (a in apps) { Kernel.dead.add(a.pid) }
            val works = Edits::class.java.getDeclaredField("works").apply { isAccessible = true }.get(Edits) as MutableCollection<*>
            for (w in works.toList()) w!!.javaClass.getMethod("drop").apply { isAccessible = true }.invoke(w)
            Edits::class.java.getDeclaredField("newest").let { it.isAccessible = true; (it.get(Edits) as MutableMap<*, *>).clear() }
            Edits::class.java.getDeclaredField("retrying").let { it.isAccessible = true; it.setBoolean(Edits, false) }
            Sched.clear(); Kernel.watchers.clear(); runCatching { for (a in apps) a.p.die() }; Sched.clear(); apps.clear(); moving = false; depth = 0
            VaultApp.app.vault = null
            dir.deleteRecursively(); VaultApp.app.noBackupFilesDir.deleteRecursively()
            assertTrue(File(snap, "vault").renameTo(dir)); assertTrue(File(snap, "nobackup").renameTo(VaultApp.app.noBackupFilesDir))
            killed = false
            Edits.tidy(); depth++; try { unlock(); openBox(); Sched.run(0) } finally { depth-- }
            val all = v.descendants("").filter { !it.isDir }.associate { it.path to textOf(it) }
            if (all["other.txt"] != "untouched") fail("KILL: another file was changed")
            for ((i, f) in fs.withIndex()) {
                val b = before[i]
                val e = entryOf(f); val at = e?.let { textOf(it) }
                if (b.deleted || f.deleted || b.last.isEmpty()) { // Tj deleted it, or was about to
                    if (e == null) { f.deleted = true; f.last = ""; f.added.clear() } else { f.deleted = false; f.last = at!!; f.added.clear() }
                    continue
                }
                val may = listOf(b.last) + inflight.filter { it.first === f }.map { it.second }
                val now = may.filter { at != null && at.startsWith(it) }.maxByOrNull { it.length } ?: may.filter { m -> f.wasDeleted && all.values.any { it.startsWith(m) } }.maxByOrNull { it.length } ?: fail("KILL: the address of ${f.name} leads to ${e?.path} = \"${at?.take(14)}\", it should be one of ${may.map { it.take(12) }}; there are ${all.mapValues { it.value.take(14) }}")
                if (now == b.last && f.addedAt + 6_000 < killedAt) for (x in b.added) if (all.values.none { x in it }) fail("KILL LOST: what was added in place to ${f.name}: $x")
                f.last = now; f.deleted = false; f.added.clear(); if (now == b.last) f.added.addAll(b.added.filter { x -> all.values.any { x in it } })
            }
            hooks = true
        }
        /** 0: room for everything; 1: none in the vault's place; 2: none for a save anywhere, but the apps can still write; 3: none at all. */
        var room = 0
        val fulls = System.getProperty("edit.full") != null
        /** Not even the kilobyte of a note fits: a file moved over the border of an encrypted folder then loses its address (known, see Edits.follow). */
        val notes = System.getProperty("edit.notes") != null
        fun room(n: Int) { room = n; EditsTest.isFull = n == 3; Steps.full = n >= 2; Steps.notes = n >= 2 && notes && rnd.nextBoolean(); note("--- " + listOf("there is room again", "the vault's place is full", "no room for another copy", "the disk is full")[n]) }
        inner class Store(val s: BlobStore) : BlobStore by s {
            override fun freeSpace() = if (room > 0) 100L else 1L shl 40
            override fun create(name: String): BlobOutput { maybe(); hit(); return s.create(name).also { hit() } }
            override fun openRead(name: String): RandomFile { maybe(); return s.openRead(name) }
            override fun openReadWrite(name: String): RandomFile { maybe(); return s.openReadWrite(name) }
            override fun rename(from: String, to: String): Boolean { maybe(); hit(); return s.rename(from, to).also { hit(); maybe() } }
            override fun delete(name: String): Boolean { maybe(); hit(); return s.delete(name).also { hit() } }
        }

        /** A file as Tj knows it, by the address the apps have for it. */
        inner class F(val code: String, val name: String, val secretAtStart: Boolean) {
            /** The newest text saved as a whole and closed properly, and what was added in place and closed properly since. */
            var last: String = name
            val added = ArrayList<String>()
            var deleted = false
            var wasDeleted = false
            var addedAt = 0L
            var log = ""
        }
        val fs = ArrayList<F>()
        inner class App(val pid: Int, val f: F, val p: ParcelFileDescriptor, val whole: Boolean, val text: String) { var wrote = false; var done = false; var stale = false }
        val apps = ArrayList<App>()
        var n = 0
        val halves = ArrayList<String>()

        fun open(): Vault = Vault.openWithKeys(Store(FileBlobStore(dir)), keys)
        fun isOpen() = VaultApp.app.vault != null
        fun box(x: Vault = v) = x.boxes.at("Private")
        fun textOf(e: Entry, x: Vault = v) = x.reader(e).use { String(it.inputStream().readBytes()) }

        fun start() {
            BoxesQuick.on(); Kernel.dead.clear(); Toast.said.clear(); Sched.clear(); Steps.full = false; Steps.notes = false; EditsTest.isFull = false
            EditsTest.root.listFiles()!!.forEach { it.deleteRecursively() }
            VaultApp.app.cacheDir.mkdirs(); VaultApp.app.noBackupFilesDir.mkdirs()
            val first = Vault.create(FileBlobStore(dir), RecoveryCode.generate())
            keys = first.keys
            first.boxes.create("", "Private", pw, pw); first.mkdir("", "Docs"); first.mkdir("Private", "Sub")
            for ((d, name) in listOf("" to "a.txt", "Docs" to "b.txt", "Private" to "c.txt")) first.importStream(d, name, ByteArrayInputStream(name.toByteArray()), name.length.toLong(), 1_000)
            first.importStream("", "other.txt", ByteArrayInputStream("untouched".toByteArray()), 9, 1_000)
            v = open(); assertTrue(v.boxes.open(box()!!, pw)); unlocked(v)
            for (p in listOf("a.txt", "Docs/b.txt", "Private/c.txt")) { val e = v.entry(p)!!; val c = Edits.saves.codeFor(v, e); Edits.expect(v, c, e); fs.add(F(c, p.substringAfterLast('/'), p.startsWith("Private"))) }
            Sched.run(0)
        }
        fun unlocked(x: Vault) { VaultApp.app.vault = x; x.onStoredAnew = { a, b -> Edits.follow(x, a, b) } }

        /** As VaultProvider.openDocument. */
        fun entryOf(f: F): Entry? = VaultApp.app.vault?.let { if (hooks && Sched.running == null && !Thread.holdsLock(Edits.STORE)) { tryAgain(f); Edits.before(f.code, true) }; it }?.let { x -> Edits.saves.origin(x, f.code)?.let { x.find(it) } }

        /** What Edits.settle does with a save that could not be stored yet; here there is only one thread, and nobody to wait for. */
        fun tryAgain(f: F) {
            val works = Edits::class.java.getDeclaredField("works").apply { isAccessible = true }.get(Edits) as Collection<*>
            for (w in works.toList()) if (w!!.javaClass.getMethod("getCode").apply { isAccessible = true }.invoke(w) == f.code) Edits::class.java.getDeclaredMethod("retry", w.javaClass).apply { isAccessible = true }.invoke(Edits, w)
        }

        var moving = false
        fun act(storing: Boolean) {
            if (fulls && rnd.nextInt(12) == 0) { if (storing) return; depth++; Sched.run(0); depth--; room(if (room == 0) rnd.nextInt(1, 4) else if (rnd.nextInt(3) == 0) rnd.nextInt(0, 4) else 0); return }
            when (rnd.nextInt(if (moving) 14 else if (storing) 17 else 22)) {
                0, 1, 2 -> { // an app opens it to save it as a whole
                    val f = fs.random(rnd)
                    if (!storing) Sched.run(0) // settle
                    Binder.pid = 1000 + ++n
                    val t = "S$n-" + "x".repeat(rnd.nextInt(0, 60)) + "."
                    val e = entryOf(f)
                    val p = try { Edits.open(f.code, "wt", VaultApp.app.vault.takeIf { e != null }, e) } catch (x: java.io.FileNotFoundException) { note("app $n: ${f.name} can't be opened to save: ${x.message}"); return }
                    note("app $n opens ${f.name} \"wt\"")
                    apps.add(App(Binder.pid, f, p, true, t))
                }
                3, 4 -> { // an app opens it to change it in place
                    val f = fs.random(rnd)
                    if (!storing) Sched.run(0)
                    Binder.pid = 1000 + ++n
                    val e = entryOf(f) ?: return
                    val p = try { Edits.open(f.code, "rw", VaultApp.app.vault, e) } catch (x: java.io.FileNotFoundException) { note("app $n: ${f.name} can't be opened \"rw\": ${x.message}"); return }
                    note("app $n opens ${f.name} \"rw\", reads \"${String(p.readAll()).take(20)}\"")
                    apps.add(App(Binder.pid, f, p, false, "[$n]"))
                }
                5, 6, 7 -> { // writes (the first half)
                    val a = apps.filter { !it.wrote && !it.done }.randomOrNull(rnd) ?: return
                    if (room == 3) return
                    Thread.sleep(5)
                    if (a.whole) a.p.write(0, a.text.substring(0, a.text.length / 2).toByteArray()) else a.p.write(a.p.channel.size(), a.text.toByteArray())
                    a.wrote = true; note("app ${a.pid - 1000} writes in ${a.f.name}")
                }
                8, 9, 10, 11, 12 -> { // writes the rest and closes it properly
                    val a = apps.filter { !it.done }.randomOrNull(rnd) ?: return
                    if (room == 3) { // its write fails: it says so, and closes its file like any other
                        a.done = true; apps.remove(a)
                        if (a.whole) { a.p.write(0, a.text.substring(0, a.text.length / 2).toByteArray()); halves.add(a.text.substring(0, a.text.length / 2)) } else if (a.wrote && !a.stale) f3(a)
                        a.p.close(); note("app ${a.pid - 1000} could not save ${a.f.name}: \"${a.text.take(12)}\""); if (!storing) { depth++; Sched.run(0); depth-- }; return
                    }
                    Thread.sleep(5)
                    if (a.whole) a.p.write(0, a.text.toByteArray()) else if (!a.wrote) a.p.write(a.p.channel.size(), a.text.toByteArray())
                    a.done = true; apps.remove(a)
                    val f = a.f
                    if (a.whole) { f.last = a.text; f.added.clear(); for (x in apps) if (x.f === f && !x.whole && x.wrote) x.stale = true } else if (!a.stale) { f.added.add(a.text); if (apps.any { it.f === f && !it.whole }) f.addedAt = Sched.now }
                    f.deleted = false
                    if (a.whole) inflight.add(f to a.text)
                    a.p.close(); note("app ${a.pid - 1000} is done with ${f.name}: \"${a.text.take(12)}\"")
                }
                13 -> { // crashes
                    val a = apps.filter { !it.done }.randomOrNull(rnd) ?: return
                    a.done = true; apps.remove(a); Kernel.dead.add(a.pid); a.p.die()
                    if (a.whole && a.wrote) halves.add(a.text.substring(0, a.text.length / 2))
                    note("app ${a.pid - 1000} crashes with ${a.f.name} open")
                }
                14 -> if (isOpen()) { val f = fs.random(rnd); val e = entryOf(f) ?: return; val to = "${f.name.take(1)}${rnd.nextInt(100)}.txt"; try { v.rename(e.path, to); note("Tj renames ${e.path} to $to") } catch (x: java.io.IOException) { note("rename failed: $x") } }
                15 -> if (isOpen()) { // moves it
                    val f = fs.random(rnd); val e = entryOf(f) ?: return
                    val to = listOf("", "Docs", "Private", "Private/Sub").random(rnd)
                    if (!v.isDir(to) || e.parent == to) return
                    if (System.getProperty("edit.still") != null && v.crossesBox(listOf(e.path), to)) return
                    moving = true; try { v.move(listOf(e.path), to); note("Tj moves ${e.path} to \"$to\"") } catch (x: java.io.IOException) { note("move failed: $x") } finally { moving = false }
                }
                16 -> lock()
                17 -> if (isOpen()) { val f = fs.random(rnd); val e = entryOf(f) ?: return; f.deleted = true; f.wasDeleted = true; f.last = ""; f.added.clear(); v.delete(listOf(e.path)); for (x in apps) if (x.f === f && !x.whole && x.wrote) x.stale = true; note("Tj deletes ${e.path}") }
                18, 19 -> unlock()
                20 -> if (isOpen()) box()?.let { if (it.isOpen) { v.boxes.close(it); note("Tj locks the folder") } }
                21 -> openBox()
            }
        }
        fun f3(a: App) { a.f.added.add(a.text) }
        fun lock() { if (!isOpen()) return; VaultApp.app.vault = null; v.boxes.closeAll(); note("LOCK") }
        fun unlock() { if (isOpen()) return; note("unlock"); val x = synchronized(Edits.STORE) { depth++; try { val o = open(); v = o; o.onStoredAnew = { a, b -> Edits.follow(o, a, b) }; Edits.deliver(o); o } finally { depth-- } }; unlocked(x); Edits.deliver(x); note("unlocked: ${show()}") }
        fun openBox() { if (!isOpen()) return; val b = box() ?: return; if (b.isOpen) return; depth++; try { assertTrue(v.boxes.open(b, pw)); Edits.deliver(v) } finally { depth-- }; note("the folder is opened: ${show()}") }
        fun show() = v.descendants("").filter { !it.isDir }.associate { it.path to runCatching { textOf(it).take(14) }.getOrElse { x -> "?$x" } }.toSortedMap()

        fun fail(s: String): Nothing { throw AssertionError("seed $seed: $s\n" + log.joinToString("\n") + "\nat the end: ${show()}\nwaiting: ${Edits.saves.waiting().size}") }

        fun go(steps: Int) {
            start(); hooks = true
            Steps.hit = { maybeInBox(); hit() }
            for (i in 1..steps) {
                val before = if (kills && rnd.nextInt(8) == 0) { depth++; Sched.run(0); depth--; inflight.clear(); killIn = rnd.nextInt(1, 40); fs.map { State(it.last, it.added.toList(), it.deleted) } } else null
                act(false); if (rnd.nextInt(3) == 0 || before != null) { val ms = listOf(0L, 100, 600, 6_000).random(rnd); Sched.run(ms) }
                if (before != null) { if (!killed) { if (rnd.nextInt(3) == 0) { killIn = -1; Sched.run(0); killNow() } else killIn = -1 }; if (killed) restart(before) }
            }
            Steps.hit = {}
            hooks = false
            if (fulls) { room(0); Steps.notes = false; Sched.run(40_000) }
            // Everybody goes home: what is still open is closed properly or dies.
            for (a in apps.toList()) { apps.remove(a); a.done = true; if (a.whole && a.wrote) halves.add(a.text.substring(0, a.text.length / 2)); Kernel.dead.add(a.pid); a.p.die(); note("app ${a.pid - 1000} ends") }
            Sched.run(100_000)
            if (fulls) lock()
            unlock(); openBox(); Sched.run(100_000)
            if (Edits.busy()) fail("working files are left")
            if (Edits.saves.waiting().isNotEmpty()) fail("a save still waits")
            check()
            root.deleteRecursively()
        }

        fun check() {
            val w = open(); w.boxes.open(w.boxes.at("Private")!!, pw)
            val all = w.descendants("").filter { !it.isDir }.associate { it.path to textOf(it, w) }
            if (all["other.txt"] != "untouched") fail("another file was changed")
            if (w.unreadable > 0 || w.boxes.at("Private")!!.unreadable > 0) fail("unreadable files")
            val mine = show(); if (mine.values.sorted() != all.values.map { it.take(14) }.sorted()) fail("the index shows ${mine.keys}, on the disk there are ${all.keys}")
            for ((p, t) in all) if ("unfinished" !in p) for (h in halves) if (h.length > 5 && t.startsWith(h) && fs.none { t.startsWith(it.last) } && t.trimEnd().length < h.length + 1) fail("$p holds half a save: $t")
            for (f in fs) {
                val e = Edits.saves.origin(w, f.code)?.let { w.find(it) }
                if (f.deleted) continue
                val there = all.filterValues { it.startsWith(f.last) }
                if (there.isEmpty()) fail("LOST: the last whole save of ${f.name}, \"${f.last.take(12)}\"")
                val at = e?.let { textOf(it, w) }
                if (!f.wasDeleted && f.last.isNotEmpty() && (at == null || !at.startsWith(f.last)) && !(fulls && there.keys.any { "(other save)" in it })) fail("the address of ${f.name} leads to ${e?.path} = \"${at?.take(14)}\", the last whole save \"${f.last.take(12)}\" is in ${there.keys}")
                for (x in f.added) if (all.values.none { x in it }) fail("LOST: what was added in place to ${f.name}: $x")
            }
        }
    }

    @Test fun randomOrders() {
        val from = (System.getProperty("edit.from") ?: "1").toInt(); val count = (System.getProperty("edit.count") ?: "400").toInt()
        val quiet = PrintStream(object : java.io.OutputStream() { override fun write(b: Int) {} })
        val out = System.out
        val bad = ArrayList<String>()
        for (seed in from until from + count) {
            System.setOut(quiet)
            val loud = System.getProperty("edit.loud") != null
            if (loud) System.setOut(out)
            val r = Run(seed, loud)
            val x = try { r.go(60); null } catch (t: Throwable) { t }
            System.setOut(out)
            if (x != null) { bad.add("seed $seed: ${x.message?.lineSequence()?.first() ?: x}"); if (bad.size <= 2) { println(x.message ?: x.stackTraceToString()); if (x !is AssertionError) println(x.stackTraceToString()) } }
            // Nothing of a failed run may disturb the next one.
            for (a in r.apps) { Kernel.dead.add(a.pid); runCatching { a.p.die() } }
            System.setOut(quiet); runCatching { VaultApp.app.vault = null; Sched.run(100_000_000) }; System.setOut(out)
        }
        println("${bad.size} of $count orders went wrong"); bad.take(40).forEach { println("  $it") }
        assertEquals(0, bad.size)
    }
}
