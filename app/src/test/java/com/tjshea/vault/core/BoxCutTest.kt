package com.tjshea.vault.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayInputStream
import kotlin.random.Random

/**
 * Every operation on encrypted folders, cut off at every single step it makes on the disk: the app killed, the power lost
 * (four ways), one step failing, the disk full. After each, the vault is opened again and every file must be there with its
 * right bytes; then the work is gone on with and must end as if nothing had happened.
 */
abstract class BoxCutBase {
    @Before fun quick() { Kdf.quickForTests = true }

    protected companion object {
        val PW = "first password"
        val PW2 = "second password"
        const val NEW = "a third password"
        val keys: VaultKeys
        val base: MemDisk
        /** Content of every file, by path, before anything is done. */
        val files = LinkedHashMap<String, ByteArray>()
        val folders = listOf("Docs/Empty one", "Money/Empty two")

        private fun content(n: Int) = Random(n + 500).nextBytes(n)

        init {
            Kdf.quickForTests = true
            val first = BoxFile.SEG - BoxFile.HEAD - BoxFile.TAG
            files["a.txt"] = content(11)
            files["Docs/x.pdf"] = content(70_001)
            files["Docs/none.txt"] = ByteArray(0)
            files["Docs/Sub/y.bin"] = content(first)
            files["Other/z.bin"] = content(140_000)
            files["Money/tax.pdf"] = content(66_002)
            files["Money/Sub/list.txt"] = content(103)
            files["Trip/Private/face.jpg"] = content(first + 1)
            files["Trip/map.png"] = content(2_004)
            val d = MemDisk()
            val v = Vault.create(CutStore(d), RecoveryCode.generate())
            v.mkdir("", "Docs"); v.mkdir("Docs", "Sub"); v.mkdir("Docs", "Empty one"); v.mkdir("", "Trip"); v.mkdir("", "Other")
            v.boxes.create("", "Money", PW.toCharArray(), PW.toCharArray())
            v.boxes.create("Trip", "Private", PW2.toCharArray(), PW2.toCharArray())
            v.mkdir("Money", "Sub"); v.mkdir("Money", "Empty two")
            for ((p, c) in files) v.importStream(parentOf(p), p.substringAfterLast('/'), ByteArrayInputStream(c), c.size.toLong(), 1_600_000_000_000 + c.size)
            v.boxes.closeAll()
            keys = v.keys
            base = d.copy()
        }

        fun Vault.unlock() { for (b in boxes.list()) if (!b.isOpen) assertTrue("no password opens ${b.path}", listOf(PW, PW2, NEW).any { boxes.open(b, it.toCharArray()) }) }
        fun Vault.box(path: String) = boxes.at(path) ?: throw AssertionError("no encrypted folder $path; there are ${boxes.list().map { it.path }}")
        fun Vault.bytes(e: Entry): ByteArray = reader(e).use { r -> if (r is BoxReader) r.checkEmpty(); r.inputStream().readBytes() }
        fun Vault.filesNow(): Map<String, ByteArray> = descendants("").filter { !it.isDir }.associate { it.path to bytes(it) }
    }

    /**
     * [act] is the operation under test. [go] goes on with it after a cut, on a vault opened again with every folder open.
     * [end]: the paths there must be at the end (default: as before). [gone]: files that [act] deletes: they may be there or not.
     * [added]: files that it brings in. [replaced]: files whose content it replaces: the old or the new one must be there.
     */
    protected fun cutEverywhere(
        what: String, act: (Vault) -> Unit, go: (Vault) -> Unit = {}, end: Map<String, ByteArray>? = files, gone: Set<String> = emptySet(),
        added: Map<String, ByteArray> = emptyMap(), replaced: Map<String, ByteArray> = emptyMap(), boxesAtEnd: Set<String>? = null, start: MemDisk = base,
    ) {
        fun open(disk: MemDisk): Pair<CutStore, Vault> { val s = CutStore(disk); return s to Vault.openWithKeys(s, keys).also { it.unlock() } }
        // Once without a fault: how many steps it takes, and that it does what it should.
        val clean = start.copy()
        val (cs, cv) = open(clean)
        cs.steps = 0
        act(cv)
        val steps = cs.steps
        assertTrue(steps > 0)
        val problems = ArrayList<String>()

        fun same(a: ByteArray, b: ByteArray) = a.contentEquals(b)
        /** Every file that must be there is there, and nothing that is there has wrong bytes. */
        fun nothingLost(v: Vault, at: String): Boolean {
            val now = try { v.filesNow() } catch (t: Throwable) { problems.add("$at: a file cannot be read: $t"); return false }
            var ok = true
            for ((p, c) in replaced) if (now.values.none { same(it, c) || same(it, files.getValue(p)) }) { problems.add("$at: LOST $p, the old version and the new; there are ${now.keys}"); ok = false }
            for ((p, c) in files) if (p !in gone && p !in replaced && now.none { (q, d) -> same(c, d) && (c.isNotEmpty() || q.substringAfterLast('/').startsWith("none")) }) { problems.add("$at: LOST $p; there are ${now.keys}"); ok = false }
            for ((q, d) in now) if ((files.values + added.values + replaced.values).none { same(it, d) }) { problems.add("$at: wrong bytes in $q (${d.size})"); ok = false }
            val dirs = v.descendants("").filter { it.isDir }.map { it.name }
            for (f in folders) if (f.substringAfterLast('/') !in dirs) { problems.add("$at: LOST the folder $f; there are $dirs"); ok = false }
            if (v.unreadable > 0 || v.boxes.orphans > 0 || v.boxes.list().any { it.unreadable > 0 }) { problems.add("$at: unreadable ${v.unreadable}, orphans ${v.boxes.orphans}, in folders ${v.boxes.list().map { it.path to it.unreadable }}"); ok = false }
            return ok
        }
        fun finished(v: Vault, at: String) {
            if (end == null) return
            val now = v.filesNow()
            if (now.keys != end.keys || end.any { (p, c) -> !same(now.getValue(p), c) }) problems.add("$at: at the end there are ${now.keys.sorted()} instead of ${end.keys.sorted()}")
            boxesAtEnd?.let { want -> val b = v.boxes.list().map { it.path }.toSet(); if (b != want) problems.add("$at: encrypted folders $b instead of $want") }
            for (b in v.boxes.list()) if (!v.boxes.ready(b)) problems.add("$at: ${b.path} is not finished")
        }

        finished(cv, "$what, no fault")
        open(clean.copy()).let { (_, v) -> finished(v, "$what, no fault, opened again"); nothingLost(v, "$what, no fault, opened again") }

        for (fault in listOf(CutStore.Fault.CUT, CutStore.Fault.ERROR, CutStore.Fault.FULL)) for (n in 1..steps) {
            if (problems.size > 20) break
            val disk = start.copy()
            val (s, v) = open(disk)
            s.steps = 0; s.fault = fault; s.at = n
            val threw = runCatching { act(v) }.exceptionOrNull()
            if (threw != null && threw !is java.io.IOException && threw !is CancelledException) problems.add("$what, $fault at $n of $steps: $threw")
            s.fault = CutStore.Fault.NONE
            if (fault == CutStore.Fault.CUT) {
                for (how in MemDisk.After.values()) for (round in 0 until if (how == MemDisk.After.MIXED) 3 else 1) {
                    val at = "$what, cut at $n of $steps, $how"
                    val after = disk.after(how, Random(n * 31 + round))
                    if (round != 1) after.age()
                    val seen = after.copy()
                    val v2 = try { open(after).second } catch (t: Throwable) { problems.add("$at: cannot be opened: $t"); continue }
                    if (!nothingLost(v2, at)) continue
                    try { go(v2) } catch (t: Throwable) { problems.add("$at, going on: $t"); continue }
                    val ok = nothingLost(v2, "$at, gone on")
                    // Lost deletes bring back what was deleted, so only then the end may hold more than it should.
                    if (ok && how == MemDisk.After.KILLED) finished(v2, "$at, gone on")
                    open(after.copy()).let { (_, v3) -> nothingLost(v3, "$at, gone on and opened again"); if (ok && how == MemDisk.After.KILLED) finished(v3, "$at, gone on and opened again") }
                    // Cut off once more, somewhere in going on.
                    val again = seen.copy()
                    val s4 = CutStore(again)
                    s4.fault = CutStore.Fault.CUT; s4.at = 1 + Random(n * 7 + how.ordinal).nextInt(30)
                    runCatching { val v4 = Vault.openWithKeys(s4, keys); v4.unlock(); go(v4) }
                    val left = again.after(MemDisk.After.values()[n % 4], Random(n))
                    if (n % 2 == 0) left.age()
                    val v5 = try { open(left).second } catch (t: Throwable) { problems.add("$at, cut again at ${s4.at}: cannot be opened: $t"); continue }
                    if (nothingLost(v5, "$at, cut again at ${s4.at}")) runCatching { go(v5) }.exceptionOrNull()?.let { problems.add("$at, cut again, going on: $it") }
                    nothingLost(v5, "$at, cut again at ${s4.at}, gone on")
                }
            } else {
                // The app lives on: what it shows must be what is there.
                val at = "$what, $fault at $n of $steps"
                nothingLost(v, "$at, still open")
                val s2 = CutStore(disk.copy())
                val v2 = Vault.openWithKeys(s2, keys).also { it.unlock() }
                if (!nothingLost(v2, "$at, opened again")) continue
                try { go(v2) } catch (t: Throwable) { problems.add("$at, going on: $t"); continue }
                nothingLost(v2, "$at, gone on")
                finished(v2, "$at, gone on")
            }
        }
        if (problems.isNotEmpty()) fail("${problems.size} problems:\n" + problems.distinct().take(25).joinToString("\n"))
    }

    protected fun p(s: String) = s.toCharArray()
    protected fun BoxResult.ok(): BoxResult { if (!finished) throw java.io.IOException("not finished: $failed cancelled=$cancelled noSpace=$noSpace"); return this }
    protected fun moved(vararg m: Pair<String, String>): Map<String, ByteArray> = files.entries.associate { (k, c) ->
        val f = m.firstOrNull { isInside(k, it.first) }
        (if (f == null) k else f.second + k.substring(f.first.length)) to c
    }
}

class BoxCutTest : BoxCutBase() {
    private val encryptDocs = { v: Vault ->
        val b = v.boxes.at("Docs") ?: v.boxes.convert("Docs", p(NEW), p(NEW))
        v.boxes.encryptRest(b).ok()
        Unit
    }

    @Test fun encryptAFolder() = cutEverywhere("encrypt", encryptDocs, encryptDocs, boxesAtEnd = setOf("Docs", "Money", "Trip/Private"))

    @Test fun changeThePassword() {
        val change = { v: Vault -> assertTrue(v.boxes.changePassword(v.box("Money"), p(PW), p(NEW), p(NEW))) }
        cutEverywhere("password", change)
    }
}

class BoxCutTurnOffTest : BoxCutBase() {
    private val off = { v: Vault -> v.boxes.at("Money")?.let { v.boxes.turnOff(it).ok() }; Unit }

    @Test fun turnOff() = cutEverywhere("turn off", off, off, boxesAtEnd = setOf("Trip/Private"))

    /** Cut off while turning off, and then Tj chooses to keep it encrypted. */
    @Test fun turnOff_butKeepItAfterAll() {
        val keep = { v: Vault ->
            val b = v.boxes.at("Money")
            if (b != null) v.boxes.encryptRest(b).ok() else { v.boxes.encryptRest(v.boxes.convert("Money", p(PW), p(PW))).ok() }
            Unit
        }
        cutEverywhere("turn off then keep", { v -> v.boxes.at("Money")?.let { v.boxes.turnOff(it).ok() }; keep(v) }, keep, boxesAtEnd = setOf("Money", "Trip/Private"))
    }
}

class BoxCutMoveTest : BoxCutBase() {
    private fun once(v: Vault, from: String, to: String) { if (v.entry(from) != null) v.move(listOf(from), to) }

    @Test fun moveIn() = cutEverywhere("move in", { once(it, "Docs", "Money") }, end = moved("Docs" to "Money/Docs"), go = { v ->
        // Tj moves it again: what came in the first time is there under its name, so the rest gets a number; deleting is Tj's. Here only: nothing lost.
    }, checkEnd = false)
    @Test fun moveOut() = cutEverywhere("move out", { once(it, "Money/Sub", "Other") }, end = moved("Money/Sub" to "Other/Sub"), checkEnd = false)
    @Test fun moveAcross() = cutEverywhere("move across", { once(it, "Trip/Private/face.jpg", "Money") }, end = moved("Trip/Private/face.jpg" to "Money/face.jpg"), checkEnd = false)
    @Test fun moveInside() = cutEverywhere("move inside", { once(it, "Money/tax.pdf", "Money/Empty two") }, end = moved("Money/tax.pdf" to "Money/Empty two/tax.pdf"), checkEnd = false)
    @Test fun renameInside() = cutEverywhere("rename inside", { it.rename("Money/Sub", "Renamed") }, end = moved("Money/Sub" to "Money/Renamed"), checkEnd = false)

    private fun cutEverywhere(what: String, act: (Vault) -> Unit, end: Map<String, ByteArray>, checkEnd: Boolean, go: (Vault) -> Unit = {}) {
        // The end is checked for the run without a fault; after a cut only that nothing is lost.
        val v = Vault.openWithKeys(CutStore(base.copy()), keys).also { it.unlock() }
        act(v)
        assertEquals(end.keys, v.filesNow().keys)
        cutEverywhere(what, act, go, if (checkEnd) end else null)
    }

    @Test fun moveTheFolderItself() = cutEverywhere("move folder", { once(it, "Money", "Other") }, end = moved("Money" to "Other/Money"), checkEnd = false, go = { once(it, "Money", "Other") })
    @Test fun moveAFolderThatHoldsOne() = cutEverywhere("move holder", { once(it, "Trip", "Other") }, end = moved("Trip" to "Other/Trip"), checkEnd = false)
    @Test fun renameTheFolderItself() = cutEverywhere("rename folder", { if (it.entry("Money") != null) it.rename("Money", "Cash") }, end = moved("Money" to "Cash"), checkEnd = false, go = { if (it.entry("Money") != null) it.rename("Money", "Cash") })
}

class BoxCutOtherTest : BoxCutBase() {
    private val extra = Random(77).nextBytes(131_000)

    @Test fun bringAFileIn() = cutEverywhere(
        "import", { it.importStream("Money", "new.bin", ByteArrayInputStream(extra), extra.size.toLong(), 5) }, end = null, added = mapOf("Money/new.bin" to extra),
    )
    @Test fun copyOut() = cutEverywhere("copy", { it.copy(listOf("Money/Sub"), "Docs") }, end = null)
    @Test fun makeAFolder() = cutEverywhere("mkdir", { it.mkdir("Money", "Another") }, end = null)
    @Test fun makeAnEncryptedFolder() = cutEverywhere("create", { it.boxes.create("Docs", "Hidden", p(NEW), p(NEW)) }, end = null)
    @Test fun deleteAFile() = cutEverywhere("delete a file", { it.delete(listOf("Money/tax.pdf")) }, end = null, gone = setOf("Money/tax.pdf"))
    @Test fun deleteTheFolder() = cutEverywhere(
        "delete the folder", { it.delete(listOf("Trip"), withBoxes = true) }, end = null, gone = setOf("Trip/Private/face.jpg", "Trip/map.png"),
    )
    @Test fun moveAllOutAndDropTheFolder() = cutEverywhere("empty it", { v ->
        for (e in v.children("Money")) v.move(listOf(e.path), "Other")
        if (!v.boxes.removeIfEmpty(v.box("Money"))) throw java.io.IOException("still there")
    }, end = null)
}
