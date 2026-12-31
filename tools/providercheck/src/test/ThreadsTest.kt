package com.tjshea.vault

import android.os.Binder
import android.os.Kernel
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.Sched
import android.widget.Toast
import com.tjshea.vault.core.*
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.io.PrintStream
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.random.Random

/**
 * Everything at once with real threads: apps that save, read and ask through the real provider, Tj who locks, unlocks, renames and moves over the
 * border of an encrypted folder. Run with -Dprov.fast=1 (short waiting times). Looks for deadlocks, lost saves, addresses that lead nowhere.
 */
class ThreadsTest {
    private val pw = "a password".toCharArray()

    private class Whole(val text: String, val t0: Long, val t1: Long, val app: Int)
    private class Added(val text: String, val tw: Long, val t0: Long, val t1: Long)
    private class F(val id: String, val code: String, val name: String) {
        val wholes: MutableList<Whole> = Collections.synchronizedList(ArrayList())
        val added: MutableList<Added> = Collections.synchronizedList(ArrayList())
    }

    private inner class Round(val seed: Int, val ms: Long, val moves: Boolean, val locks: Boolean, val boxLocks: Boolean) {
        val root = ProviderTest.root
        val app = ProviderTest.app
        val dir = File(root, "vault")
        val pro = VaultProvider()
        lateinit var keys: VaultKeys
        val log: MutableList<String> = Collections.synchronizedList(ArrayList())
        val t00 = System.nanoTime()
        fun now() = (System.nanoTime() - t00) / 1000
        fun note(s: String) { log.add("${now()} [${Thread.currentThread().name}] $s") }
        val io = Executors.newSingleThreadExecutor { r -> Thread(r, "vault-io").apply { isDaemon = true } }
        val jobs = Executors.newSingleThreadExecutor { r -> Thread(r, "vault-job").apply { isDaemon = true } }
        val jobRuns = AtomicBoolean()
        @Volatile var cancelJob = false
        val stop = AtomicBoolean()
        val n = AtomicInteger()
        val progress = AtomicLong()
        val wrong: MutableList<String> = Collections.synchronizedList(ArrayList())
        @Volatile var slowest = 0L; @Volatile var slowestWhat = ""
        val fs = ArrayList<F>()
        val appendLock = Any()
        val missing = AtomicInteger()

        fun v(): Vault? = app.vault
        fun open(): Vault = Vault.openWithKeys(FileBlobStore(dir), keys)
        fun onMain(what: () -> Unit) { val d = CountDownLatch(1); app.main.post { try { what() } finally { d.countDown() } }; if (!d.await(30, TimeUnit.SECONDS)) { wrong.add("main hangs"); dump() } }
        fun dump() { val sb = StringBuilder("ALL THREADS\n"); for ((t, st) in Thread.getAllStackTraces()) if (t.name.startsWith("vault") || t.name.startsWith("app") || t.name == "main" || t.name == "FileObserver") { sb.append(t.name).append(" ").append(t.state).append('\n'); st.take(25).forEach { sb.append("    at ").append(it).append('\n') } }; log.add(sb.toString()); OUT.println(sb) }

        // ---- VaultApp
        /** The real one asks Android to tell others (two calls to another process). */
        val slowChange = System.getProperty("prov.slowchange")?.toInt() ?: 0
        fun unlocked(x: Vault) { x.onStoredAnew = { a, b -> Edits.follow(x, a, b) }; if (slowChange > 0) x.onChange = { Thread.sleep(java.util.concurrent.ThreadLocalRandom.current().nextLong(0, slowChange.toLong())) }; app.vault = x; io.execute { Edits.deliver(x) } }
        fun lock() { val x = app.vault ?: return; app.vault = null; cancelJob = true; x.boxes.closeAll(); VaultProvider.closeOpened(); note("LOCK") }
        fun unlock(box: Boolean) = io.submit {
            if (app.vault != null) return@submit
            val end = System.currentTimeMillis() + 60_000
            while (jobRuns.get() && System.currentTimeMillis() < end) Thread.sleep(1)
            val x = synchronized(Edits.STORE) { open().also { Edits.deliver(it) } }
            onMain { unlocked(x) }
            note("unlocked")
            if (box) openBox(x)
        }
        fun openBox(x: Vault) { runCatching { x.boxes.at("Private")?.let { if (!it.isOpen && x.boxes.open(it, pw)) { Edits.deliver(x); note("folder opened") } } } }

        // ---- the apps
        fun <T> timed(what: String, f: () -> T): T { val t = System.nanoTime(); try { return f() } finally { val d = (System.nanoTime() - t) / 1_000_000; if (d > slowest) { slowest = d; slowestWhat = what } } }
        fun open(f: F, mode: String): ParcelFileDescriptor? = try { timed("open $mode") { pro.openDocument(f.id, mode, null) } } catch (x: java.io.FileNotFoundException) { note("${f.name} \"$mode\": ${x.message}"); null } catch (x: java.io.IOException) { if (mode == "r") { missing.incrementAndGet(); note("${f.name} r: $x"); null } else throw x }

        fun appLoop(rnd: Random) {
            while (!stop.get()) {
                progress.incrementAndGet()
                val k = n.incrementAndGet()
                Binder.pid = 1000 + k
                val f = fs.random(rnd)
                try {
                    when (rnd.nextInt(20)) {
                        in 0..5 -> { // as a whole
                            val t = "S$k-" + "x".repeat(rnd.nextInt(0, 60)) + "."
                            val p = open(f, "wt") ?: continue
                            p.write(0, t.substring(0, t.length / 2).toByteArray()); if (rnd.nextInt(3) == 0) Thread.sleep(rnd.nextLong(0, 30))
                            p.write(0, t.toByteArray())
                            val a = now(); p.close(); val b = now(); f.wholes.add(Whole(t, a, b, k)); note("app $k saved ${f.name}: $t")
                        }
                        in 6..11 -> { // in place
                            val p = open(f, "rw") ?: continue
                            Thread.sleep(rnd.nextLong(0, 20))
                            for (i in 0..rnd.nextInt(0, 3)) {
                                val t = "[$k.$i]"
                                Thread.sleep(6)
                                val tw = now(); synchronized(appendLock) { p.write(p.size(), t.toByteArray()) }
                                note("app $k writes $t in ${f.name}")
                                if (rnd.nextInt(2) == 0) Thread.sleep(rnd.nextLong(0, 200))
                                pending.get().add(Added(t, tw, 0, 0))
                            }
                            val a = now(); p.close(); val b = now(); for (x in pending.get()) f.added.add(Added(x.text, x.tw, a, b)); pending.get().clear(); note("app $k closed ${f.name}")
                        }
                        in 12..14 -> timed("query") { runCatching { pro.queryDocument(f.id, null) }.onFailure { if (it !is java.io.FileNotFoundException) wrong.add("query: $it") } }
                        in 15..16 -> open(f, "r")?.let { it.readAll(); it.close() }
                        17 -> { // the bare file
                            val t = "S$k-" + "d".repeat(rnd.nextInt(0, 60)) + "."
                            val p = open(f, "wt") ?: continue
                            p.detachFd(); Thread.sleep(rnd.nextLong(0, 30)); p.write(0, t.toByteArray())
                            val a = now(); p.reallyClose(); val b = now() + 60_000; f.wholes.add(Whole(t, a, b, k)); note("app $k saved ${f.name} (bare): $t")
                        }
                        18 -> { // crashes
                            val p = open(f, if (rnd.nextBoolean()) "wt" else "rw") ?: continue
                            if (rnd.nextBoolean()) p.write(p.size(), "crash".toByteArray()); Kernel.dead.add(1000 + k); p.die(); note("app $k crashed with ${f.name}")
                        }
                        19 -> { val p = open(f, "rw") ?: continue; if (rnd.nextInt(4) == 0) p.closeWithError("no") else p.close() } // only looked
                    }
                } catch (x: Throwable) { wrong.add("app $k: $x ${x.stackTrace.take(6)}"); note("app $k: $x") }
                if (rnd.nextInt(3) == 0) Thread.sleep(rnd.nextLong(0, 40))
            }
        }
        val pending = ThreadLocal.withInitial { ArrayList<Added>() }

        fun entryOf(x: Vault, f: F) = Edits.saves.origin(x, f.code)?.let { x.find(it) }

        fun tjLoop(rnd: Random) {
            while (!stop.get()) {
                progress.incrementAndGet()
                Thread.sleep(rnd.nextLong(0, 60))
                val x = v()
                when (if (System.getProperty("prov.moremoves") != null && rnd.nextBoolean()) 9 else rnd.nextInt(12)) {
                    0 -> if (locks) onMain { lock() }
                    1, 2, 3 -> if (x == null) unlock(rnd.nextInt(3) > 0).get(60, TimeUnit.SECONDS)
                    4 -> if (boxLocks && x != null) onMain { x.boxes.at("Private")?.let { cancelJob = true; x.boxes.close(it); VaultProvider.closeOpened(it); note("folder locked") } }
                    5, 6 -> if (x != null) io.submit { openBox(x) }.get(60, TimeUnit.SECONDS)
                    7, 8 -> if (x != null) { val f = fs.random(rnd); val e = entryOf(x, f) ?: continue; io.submit { try { x.rename(e.path, "${f.name.take(1)}${rnd.nextInt(100)}.txt"); note("renamed ${f.name}") } catch (y: java.io.IOException) { note("rename: $y") } }.get(60, TimeUnit.SECONDS) }
                    9, 10, 11 -> if (moves && x != null && !jobRuns.get()) {
                        val f = fs.random(rnd); val e = entryOf(x, f) ?: continue; val to = listOf("", "Docs", "Private").random(rnd)
                        jobRuns.set(true); cancelJob = false
                        jobs.execute { try { if (e.parent != to) { note("moving ${f.name} (${e.path}) to \"$to\""); x.move(listOf(e.path), to, BoxWork(cancelled = { cancelJob })); note("moved ${f.name} to \"$to\"") } } catch (y: java.io.IOException) { note("move: $y") } finally { jobRuns.set(false) } }
                    }
                }
            }
        }

        fun plain0(m: Map<String, String>) = m.keys.filter { "save)" !in it }
        fun textOf(e: Entry, x: Vault) = x.reader(e).use { String(it.inputStream().readBytes()) }
        fun all(x: Vault) = x.descendants("").filter { !it.isDir }.associate { it.path to textOf(it, x) }.toSortedMap()

        fun go(): String? {
            Sched.real = true; BoxesQuick.on(); Kernel.dead.clear(); Toast.said.clear()
            root.listFiles()!!.forEach { it.deleteRecursively() }; app.cacheDir.mkdirs(); app.noBackupFilesDir.mkdirs()
            val first = Vault.create(FileBlobStore(dir), RecoveryCode.generate()); keys = first.keys
            first.boxes.create("", "Private", pw, pw); first.mkdir("", "Docs")
            for ((d, name) in listOf("" to "a.txt", "Docs" to "b.txt", "Private" to "c.txt")) first.importStream(d, name, ByteArrayInputStream(name.toByteArray()), name.length.toLong(), 1_000)
            first.importStream("", "other.txt", ByteArrayInputStream("untouched".toByteArray()), 9, 1_000)
            val x = open(); assertTrue(x.boxes.open(x.boxes.at("Private")!!, pw)); onMain { unlocked(x) }
            for (p in listOf("a.txt", "Docs/b.txt", "Private/c.txt")) { val e = x.entry(p)!!; val u = VaultProvider.addressFor(x, e, true); fs.add(F(u.id, Edits.saves.codeFor(x, e), p.substringAfterLast('/'))) }
            Thread.sleep(100)
            val ts = (1..4).map { i -> Thread({ appLoop(Random(seed * 100 + i)) }, "app$i") } + Thread({ tjLoop(Random(seed * 100)) }, "app-tj")
            ts.forEach { it.isDaemon = true; it.start() }
            val end = System.currentTimeMillis() + ms
            var last = -1L; var since = System.currentTimeMillis()
            while (System.currentTimeMillis() < end) { Thread.sleep(50); val p = progress.get(); if (p != last) { last = p; since = System.currentTimeMillis() } else if (System.currentTimeMillis() - since > 15_000) { dump(); return "nothing moves any more" } }
            stop.set(true)
            for (t in ts) { t.join(30_000); if (t.isAlive) { dump(); return "${t.name} hangs" } }
            jobs.submit {}.get(60, TimeUnit.SECONDS)
            if (v() == null) unlock(true).get(60, TimeUnit.SECONDS)
            val z = v()!!; io.submit { openBox(z) }.get(60, TimeUnit.SECONDS)
            val quiet = System.currentTimeMillis() + 20_000
            while ((Edits.busy() || Edits.saves.waiting().isNotEmpty()) && System.currentTimeMillis() < quiet) Thread.sleep(20)
            Thread.sleep(150); io.submit {}.get(); onMain {}
            if (Edits.busy()) { dump(); return "working files are left" }
            if (Edits.saves.waiting().isNotEmpty()) return "a save still waits: ${Edits.saves.waiting().map { fs.firstOrNull { f -> f.code == it.code }?.name + " " + it.beside }}"
            if (wrong.isNotEmpty()) return wrong.first()
            val have = all(z)
            note("AT THE END: $have")
            if (have["other.txt"] != "untouched") return "another file was changed"
            // As stored on the disk
            val w = open(); w.boxes.open(w.boxes.at("Private")!!, pw)
            val disk = all(w); if (disk.values.sorted() != have.values.sorted()) return "the index shows $have, the disk has $disk"
            for (f in fs) {
                val ws = f.wholes.toList()
                for (s in ws) if (have.values.none { it.startsWith(s.text) } && ws.none { it !== s && it.t1 >= s.t0 }) return "LOST: ${f.name} ${s.text} closed at ${s.t0}"
                for (a in f.added.toList()) if (have.values.none { a.text in it } && ws.none { it.t1 >= a.tw }) return "LOST: ${f.name} ${a.text} written at ${a.tw}, closed at ${a.t0}"
                if (!Edits.saves.has(f.code)) { note("the address of ${f.name} was ended"); ended++; continue }
                val e = entryOf(z, f) ?: return "the address of ${f.name} leads nowhere: ${Edits.saves.origin(z, f.code)?.let { it.path + " box " + it.box?.path }}; there are ${plain0(have)}"
                if (ws.isNotEmpty()) { val top = ws.filter { s -> ws.none { it.t0 > s.t1 } }; val t = textOf(e, z); if (top.none { t.startsWith(it.text) }) return "the address of ${f.name} leads to ${e.path} = $t, the last saves are ${top.map { it.text }}, there are $have" }
            }
            if (fs.any { !Edits.saves.has(it.code) }) { ended++; onMain { app.vault = null }; return null }
            val plain = have.keys.filter { "save)" !in it }
            if (plain.size != fs.size + 1) return "DOUBLED: there are ${plain.map { "$it=${have[it]!!.take(9)}" }}"
            // Into the encrypted folder, and saved once more: nothing of it in a normal folder.
            for ((i, f) in fs.withIndex()) {
                if (!Edits.saves.has(f.code)) continue
                val e = entryOf(z, f)!!
                if (e.parent != "Private") z.move(listOf(e.path), "Private")
                Binder.pid = 900_000 + i
                val t = "final $i"; val p = pro.openDocument(f.id, "wt", null); p.write(0, t.toByteArray()); p.close(); Thread.sleep(20)
                val until = System.currentTimeMillis() + 5_000; while (Edits.busy() && System.currentTimeMillis() < until) Thread.sleep(5)
                val g = entryOf(z, f); if (g?.box == null || textOf(g, z) != t) return "after the move the save of ${f.name} is in ${all(z).filterValues { it == t }}"
            }
            io.shutdown(); jobs.shutdown()
            onMain { app.vault = null }
            return null
        }
    }

    companion object { val OUT: PrintStream = System.out; var ended = 0 }

    @Test fun everythingAtOnce() {
        val from = (System.getProperty("prov.from") ?: "1").toInt(); val count = (System.getProperty("prov.count") ?: "10").toInt(); val ms = (System.getProperty("prov.ms") ?: "3000").toLong()
        val bad = ArrayList<String>()
        val quiet = PrintStream(object : java.io.OutputStream() { override fun write(b: Int) {}; override fun write(b: ByteArray, o: Int, l: Int) {} })
        var slow = 0L; var slowWhat = ""; var saves = 0; var adds = 0; var miss = 0
        for (s in from until from + count) {
            System.setOut(quiet)
            val r = Round(s, ms, moves = System.getProperty("prov.nomoves") == null, locks = System.getProperty("prov.nolocks") == null, boxLocks = System.getProperty("prov.noboxlocks") == null)
            val x = try { r.go() } catch (t: Throwable) { "$t ${t.stackTrace.take(12)}" }
            System.setOut(OUT)
            saves += r.fs.sumOf { it.wholes.size }; adds += r.fs.sumOf { it.added.size }
            miss += r.missing.get()
            if (r.slowest > slow) { slow = r.slowest; slowWhat = r.slowestWhat }
            if (x != null) { bad.add("seed $s: $x"); println("seed $s: $x"); File("build/threads-$s.log").writeText(x + "\n" + r.log.joinToString("\n")) }
            System.setOut(quiet); runCatching { ProviderTest.app.vault = null; Thread.sleep(600) }; System.setOut(OUT)
        }
        println("${bad.size} of $count rounds went wrong; $saves whole saves, $adds added in place; slowest call: $slow ms ($slowWhat); $miss reads met a file that was just replaced; addresses ended in $ended rounds")
        Sched.real = false
        assertEquals(bad.joinToString("\n"), 0, bad.size)
    }
}
