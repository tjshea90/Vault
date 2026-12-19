package com.tjshea.vault.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import kotlin.random.Random

/**
 * Review of the storage core (2026-12-19): each test states what SHOULD hold. A failing test is a proven finding.
 * Written for the 2026-12-19 data-safety pass; every one of them failed on 1.1.0.
 */
class DataSafetyTest {
    @get:Rule val tmp = TemporaryFolder()

    private val code = RecoveryCode.generate()
    private val H = BlobFooter.HEAD
    private val T = BlobFooter.TAIL

    private fun data(n: Int, seed: Int = n): ByteArray = Random(seed).nextBytes(n)
    private fun source(n: Int, seed: Int = n): File = tmp.newFile().apply { writeBytes(data(n, seed)); setLastModified(1_650_000_000_000) }
    private fun Vault.content(path: String): ByteArray {
        val out = ByteArrayOutputStream()
        exportTo(entry(path) ?: error("missing $path; have ${descendants("").map { it.path }}"), out)
        return out.toByteArray()
    }
    private fun dataDir(dir: File) = File(dir, BlobStore.DATA_DIR)
    private fun moving(dir: File) = dataDir(dir).listFiles()!!.single { it.name.startsWith(BlobStore.MOVING_PREFIX) }

    /** A Vault whose load (and so its recovery of cut-off moves) "crashes" at [step], as a power cut would. */
    private fun openCrashingAt(store: BlobStore, keys: VaultKeys, step: Int): Vault {
        val salt = KeyFile.parse(store.readKeyFile()!!).salt
        val c = Vault::class.java.getDeclaredConstructor(BlobStore::class.java, VaultKeys::class.java, ByteArray::class.java)
        c.isAccessible = true
        val v = c.newInstance(store, keys, salt)
        v.crashAt = step
        v.load(null)
        return v
    }

    // ------------------------------------------------------------------------------------------------------------
    // F1: recoverMove never notes the length it chose. A file whose length differs from its first note (it grew
    // before the move, and the cut came before the corrected note) is finished with its real length; if THAT
    // finish is cut off too, the next open ignores the good footer (wrong length in the note) and wraps the
    // backup and footer into the content.

    @Test fun f1_grewBeforeMove_thenTheRecoveryIsCutOff_fileMustStayWhole() {
        val bad = ArrayList<String>()
        for (step in 2..5) {
            val dir = tmp.newFolder("f1-$step")
            val v = Vault.create(FileBlobStore(dir), code)
            val n = H + T + 9_000
            val src = source(n, 30 + step)
            v.crashAt = 1 // right after the rename, before the corrected note
            try { v.adopt("", "film.mp4", 5, (n - 3000).toLong()) { v.store.moveInFile(src.path, it) } } catch (_: Vault.Crash) {}
            openCrashingAt(FileBlobStore(dir), v.keys, step) // the recovery itself is cut off at [step]
            val r = Vault.openWithKeys(FileBlobStore(dir), v.keys)
            val got = runCatching { r.content("film.mp4") }.getOrNull()
            if (got == null || !got.contentEquals(data(n, 30 + step))) bad.add("recovery cut at step $step: ${got?.size ?: "missing"} bytes instead of $n")
        }
        assertTrue(bad.joinToString("\n"), bad.isEmpty())
    }

    /** Control: the same double cut without a length change is handled (so F1 is specific to the unnoted length). */
    @Test fun control_recoveryCutOff_withoutGrowth_isFine() {
        for (step in 2..5) {
            val dir = tmp.newFolder("c-$step")
            val v = Vault.create(FileBlobStore(dir), code)
            val n = H + T + 9_000
            val src = source(n, 40 + step)
            v.crashAt = 1
            try { v.adopt("", "film.mp4", 5, n.toLong()) { v.store.moveInFile(src.path, it) } } catch (_: Vault.Crash) {}
            openCrashingAt(FileBlobStore(dir), v.keys, step)
            assertArrayEquals("step $step", data(n, 40 + step), Vault.openWithKeys(FileBlobStore(dir), v.keys).content("film.mp4"))
        }
    }

    /** Same, when the note itself was lost (no IV): a recovery cut off while appending its backup. */
    @Test fun f1b_noteLost_thenTheRecoveryIsCutOffInItsBackup_fileMustStayWhole() {
        val dir = tmp.newFolder("f1b")
        val v = Vault.create(FileBlobStore(dir), code)
        val n = H + 50_000
        val src = source(n, 7)
        v.crashAt = 1
        try { v.adopt("", "a.bin", 5, n.toLong()) { v.store.moveInFile(src.path, it) } } catch (_: Vault.Crash) {}
        dataDir(dir).listFiles()!!.single { it.name.startsWith(BlobStore.JOURNAL_PREFIX) }.delete()
        openCrashingAt(FileBlobStore(dir), v.keys, 2)
        val r = Vault.openWithKeys(FileBlobStore(dir), v.keys)
        val e = r.children(Vault.RECOVERED).single()
        val got = r.content(e.path)
        assertEquals("length after two cut-off finishes", n, got.size)
        assertArrayEquals(data(n, 7), got)
    }

    // ------------------------------------------------------------------------------------------------------------
    // F2: bytes after the noted length that are not exactly the backup's start are kept as the file's own. After a
    // power cut, an appended region can read back as zeros (f2fs: size checkpointed before the data blocks).

    @Test fun f2_backupRegionReadsAsZerosAfterAPowerCut_fileMustStayWhole() {
        val dir = tmp.newFolder("f2")
        val v = Vault.create(FileBlobStore(dir), code)
        val n = H + 40_000
        val src = source(n, 8)
        v.crashAt = 2 // backup appended (not yet synced, in real life), no footer
        try { v.adopt("", "z.bin", 5, n.toLong()) { v.store.moveInFile(src.path, it) } } catch (_: Vault.Crash) {}
        val m = moving(dir)
        RandomAccessFile(m, "rw").use { f -> f.seek(n.toLong()); f.write(ByteArray((m.length() - n).toInt())) }
        val r = Vault.openWithKeys(FileBlobStore(dir), v.keys)
        val got = r.content("z.bin")
        assertEquals("length", n, got.size)
        assertArrayEquals(data(n, 8), got)
    }

    // ------------------------------------------------------------------------------------------------------------
    // F3: the read-back check at the end of convert() runs after the backup is gone, and when it fails, adopt's catch
    // calls finishOne(), which accepts the file as it is. Here another app still had the file open and wrote at its
    // old end while Vault appended its backup (a stalled download picked up by the inbox or the picker).

    private class Writer(private val inner: FileBlobStore) : BlobStore by inner {
        var injected = false
        override fun openReadWrite(name: String): RandomFile {
            val f = inner.openReadWrite(name)
            if (!name.startsWith(BlobStore.MOVING_PREFIX) || injected) return f
            val end = f.length
            return object : RandomFile by f {
                var appended = false
                override fun write(pos: Long, buf: ByteArray, off: Int, len: Int) {
                    if (pos >= end) appended = true
                    f.write(pos, buf, off, len)
                }
                override fun sync() {
                    if (appended && !injected) { injected = true; f.write(end, ByteArray(4096) { 0x55 }, 0, 4096) }
                    f.sync()
                }
            }
        }
    }

    @Test fun f3_aMoveWhoseCheckFails_isNotSilentlyAccepted() {
        val dir = tmp.newFolder("f3")
        val store = Writer(FileBlobStore(dir))
        val v = Vault.create(store, code)
        val n = H + T + 1000
        val src = source(n, 9)
        val e = runCatching { v.adopt("", "dl.mp4", 5, n.toLong()) { v.store.moveInFile(src.path, it) } }
        assertTrue("the other app wrote", store.injected)
        val ok = e.getOrNull() != null && v.content("dl.mp4").contentEquals(data(n, 9))
        val accepted = e.getOrNull() != null
        assertTrue("adopt returned a file (accepted=$accepted) whose content is ${if (ok) "right" else "WRONG"}", ok || !accepted)
    }

    // ------------------------------------------------------------------------------------------------------------
    // F4: working-file prefixes are matched in the vault folder itself with any suffix, so Tj's own (hidden) files
    // there named .j-*, .k-* are deleted at the next open, .t-* after an hour, and .m-* are swallowed.

    @Test fun f4_tjsOwnDotFilesInTheVaultFolder_areNeverDeleted() {
        val dir = tmp.newFolder("f4")
        val v = Vault.create(FileBlobStore(dir), code)
        val files = listOf(".j-notes.txt", ".k-list.txt", ".t-shirt.jpg").map { File(dir, it).apply { writeBytes(data(5000, it.length)) } }
        files.last().setLastModified(System.currentTimeMillis() - 2 * 3600_000L)
        Vault.openWithKeys(FileBlobStore(dir), v.keys)
        val gone = files.filter { !it.exists() }.map { it.name }
        assertTrue("deleted: $gone", gone.isEmpty())
    }

    // ------------------------------------------------------------------------------------------------------------
    // F5: the inbox takes folders holding a vault key file (another vault, or a backup copy of this one), against the
    // rule "never take any folder holding a .vk into the vault"; the picker obeys it, the inbox does not.

    @Test fun f5_inbox_neverTakesAFolderHoldingAVault() {
        val dir = tmp.newFolder("f5")
        val v = Vault.create(FileBlobStore(dir), code)
        v.importStream("", "a.bin", data(3000).inputStream(), 3000, 1)
        val backup = File(dir, "Vault backup").apply { mkdirs() }
        File(dir, KeyFile.NAME).copyTo(File(backup, KeyFile.NAME))
        dataDir(dir).listFiles()!!.filter { !it.name.startsWith(".") }.forEach { it.copyTo(File(backup, ".data/${it.name}")) }
        File(backup, ".data/.nomedia").writeBytes(ByteArray(0))
        listOf(backup).plus(backup.walkTopDown().toList()).forEach { it.setLastModified(1_600_000_000_000) }
        v.takeInbox("", System.currentTimeMillis())
        assertTrue("the backup's key file is still where it was", File(backup, KeyFile.NAME).isFile)
    }

    // ------------------------------------------------------------------------------------------------------------
    // F6: finishPendingMoves lists the moving files twice; when the second listing comes back empty (listFiles() is
    // null on an I/O error, and the code reads that as "no files"), every note of a pending move is deleted.

    private class FlakyList(private val inner: FileBlobStore) : BlobStore by inner {
        var calls = 0
        override fun named(prefix: String): List<BlobInfo> =
            if (prefix == BlobStore.MOVING_PREFIX && calls++ < 2) emptyList() else inner.named(prefix)
    }

    @Test fun f6_aFailedListingNeverDeletesTheNotesOfPendingMoves() {
        val dir = tmp.newFolder("f6")
        val v = Vault.create(FileBlobStore(dir), code)
        val n = H + 20_000
        val src = source(n, 11)
        v.crashAt = 2
        try { v.adopt("Films", "b.mp4", 5, n.toLong()) { v.store.moveInFile(src.path, it) } } catch (_: Vault.Crash) {}
        Vault.openWithKeys(FlakyList(FileBlobStore(dir)), v.keys) // one open with a bad listing
        val r = Vault.openWithKeys(FileBlobStore(dir), v.keys)
        val e = r.entry("Films/b.mp4")
        val got = e?.let { r.content(it.path) } ?: r.children(Vault.RECOVERED).singleOrNull()?.let { r.content(it.path) }
        assertTrue("name kept: ${e != null}; length ${got?.size} of $n", e != null && got!!.contentEquals(data(n, 11)))
    }

    // ------------------------------------------------------------------------------------------------------------
    // F7: a complete, checked copy left under its temporary name is "kept, never thrown away", but a read error
    // while it is looked at counts as "incomplete" and it is deleted.

    private class FlakyRead(private val inner: FileBlobStore) : BlobStore by inner {
        override fun openRead(name: String): RandomFile =
            if (name.startsWith(BlobStore.TEMP_PREFIX)) throw IOException("I/O error") else inner.openRead(name)
    }

    @Test fun f7_aCheckedCopyIsNotDeletedOnAReadError() {
        val dir = tmp.newFolder("f7")
        val v = Vault.create(FileBlobStore(dir), code)
        v.importStream("D", "kept.bin", data(9000, 1).inputStream(), 9000, 3)
        val f = dataDir(dir).listFiles()!!.single { !it.name.startsWith(".") }
        val t = File(f.parentFile, BlobStore.TEMP_PREFIX + f.name)
        assertTrue(f.renameTo(t))
        t.setLastModified(System.currentTimeMillis() - 3 * 3600_000L)
        Vault.openWithKeys(FlakyRead(FileBlobStore(dir)), v.keys)
        assertTrue("the only copy was deleted", t.exists())
    }

    // ------------------------------------------------------------------------------------------------------------
    // F8: a move that can never be finished (here: the head cannot be read) leaves the file as .m- in the hidden data
    // folder: gone from where it was, and never listed.

    private class BadHead(private val inner: FileBlobStore) : BlobStore by inner {
        override fun openReadWrite(name: String): RandomFile {
            val f = inner.openReadWrite(name)
            if (!name.startsWith(BlobStore.MOVING_PREFIX)) return f
            return object : RandomFile by f {
                override fun read(pos: Long, buf: ByteArray, off: Int, len: Int): Int =
                    if (pos < 4096) throw IOException("bad sector") else f.read(pos, buf, off, len)
            }
        }
    }

    @Test fun f8_aMoveThatCannotFinish_isStillVisibleSomewhere() {
        val dir = tmp.newFolder("f8")
        val v = Vault.create(BadHead(FileBlobStore(dir)), code)
        val n = 100_000
        val src = source(n, 12)
        val r = runCatching { v.adopt("", "c.bin", 5, n.toLong(), { v.store.moveOutFile(it, src.path) }) { v.store.moveInFile(src.path, it) } }
        val again = Vault.openWithKeys(BadHead(FileBlobStore(dir)), v.keys)
        val visible = src.exists() || again.count() > 0 || FileBlobStore(dir).inbox().isNotEmpty()
        assertTrue("adopt: ${r.exceptionOrNull()?.message}; original gone, vault shows ${again.count()} files, " +
            "files in the data folder: ${dataDir(dir).list()?.toList()}", visible)
    }

    // ------------------------------------------------------------------------------------------------------------
    // F9: a file of Tj's in the vault folder whose name is 20 lowercase hex digits is taken for a 1.0.3 stored file:
    // never offered as inbox, moved into the hidden data folder by tidy(), and counted as unreadable.

    @Test fun f9_aHexNamedFileOfTjsInTheVaultFolder_staysVisible() {
        val dir = tmp.newFolder("f9")
        Vault.create(FileBlobStore(dir), code)
        val mine = File(dir, "0123456789abcdef0123").apply { writeBytes(data(5000)) }
        val v = Vault.openWithCode(FileBlobStore(dir), code)
        v.tidy(v.unmoved())
        assertTrue("moved into the hidden data folder: ${!mine.exists()}, unreadable=${v.unreadable}", mine.exists())
    }
}
